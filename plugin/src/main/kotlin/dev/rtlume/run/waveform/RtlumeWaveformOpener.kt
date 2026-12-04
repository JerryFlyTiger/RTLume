package dev.rtlume.run.waveform

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.OSProcessHandler
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.UserDataHolderEx
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import dev.rtlume.lsp.RtlumeLspClientDescriptor
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import dev.rtlume.lsp.RtlumeLspNotifications
import dev.rtlume.lsp.SlangWcpSentinel
import dev.rtlume.project.RtlumeProjectPaths
import dev.rtlume.run.waveform.embedded.BridgeState
import dev.rtlume.run.waveform.embedded.EmbeddedEligibility
import dev.rtlume.run.waveform.embedded.RtlumeWcpBridgeService
import dev.rtlume.settings.RtlumeSettings
import org.eclipse.lsp4j.ExecuteCommandParams
import org.jetbrains.annotations.TestOnly
import java.io.File
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CancellationException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * "Open Waveform" (PLAN.md §4 M5c spec 3): sends `slang.openWaveform` to a
 * running RTLume LSP client when - and only when - the viewer named by the
 * effective `wcpCommand` can actually start ([RtlumeWaveformViewer]);
 * otherwise falls back to an external/system-default program. Never sends
 * the command in the fallback case - see [RtlumeWaveformViewer]'s KDoc for
 * why.
 *
 * Exception (M32 C2): when this slang-server start went through the embedded viewer (bridge state is not `NONE`)
 * and the embedded verdict is `ELIGIBLE`, the command is sent without consulting `isAvailable`, because the shim
 * or the existing link takes over.
 *
 * Sentinel gate (M33 S2a): before every send, the slang-server WCP sentinel ([SlangWcpSentinel]) is asked. Only a
 * sentinel that can send (or none, for the Socket channel) lets the command through; a dead or not yet connected
 * WCP link falls back to the external program with a notification instead.
 *
 * Fallback order (M33 S2b2): the configured external viewer, then `surfer <file>` when the effective wcpCommand's
 * first token names `surfer` and it can be found, then the system default program ([chooseFallback]).
 *
 * Queue (M33 S2b1): opens of one project run one at a time, and after a send the opener waits briefly for the
 * sentinel to settle, so the next open sees DEAD (greeting failure) instead of a stale LINKED/AWAITING.
 */
object RtlumeWaveformOpener {

    /** How long the pooled-thread `slang.openWaveform` send may block before giving up (spec 3: "有 timeout，不阻塞 EDT"). */
    private const val SEND_TIMEOUT_MILLIS = 10_000

    /** Seam for fake-server/unit tests to observe the fallback without actually spawning a process or a file manager. */
    interface Fallback {
        fun openWithExternalViewer(path: String, viewerPath: String)
        fun openWithSystemDefault(path: String)
        fun openWithSurfer(path: String, surferPath: String)
    }

    private object DefaultFallback : Fallback {
        override fun openWithExternalViewer(path: String, viewerPath: String) {
            // Fire-and-forget (spec 3): OSProcessHandler.startNotify doesn't
            // wait for the process, matching how GTKWave is opened for run
            // configurations (PLAN.md §4 M5 開工前偵察).
            OSProcessHandler(GeneralCommandLine(viewerPath, path)).startNotify()
        }

        override fun openWithSurfer(path: String, surferPath: String) {
            // Same fire-and-forget spawn as the external viewer: `surfer <file>`.
            OSProcessHandler(GeneralCommandLine(surferPath, path)).startNotify()
        }

        override fun openWithSystemDefault(path: String) {
            // PLAN.md §4 M5c 第 1 輪冷讀 item 4: RevealFileAction.openFile only
            // *selects* the file in Finder/Explorer, it doesn't open it.
            // BrowserUtil.open on a non-URL path routes through
            // Desktop.Action.OPEN (~/Developer/intellij-community
            // platform/platform-api/src/com/intellij/ide/browsers/BrowserLauncherAppless.kt),
            // which actually launches the file's default application.
            BrowserUtil.open(path)
        }
    }

    @TestOnly
    var fallback: Fallback = DefaultFallback

    /**
     * @param path absolute path to the `.vcd`/`.fst` file to open.
     */
    fun openWaveform(project: Project, path: String) {
        // PLAN.md §4 M5c 第 1 輪冷讀 item 3: reading the three config files and
        // doing a PATH lookup (possibly a login-shell spawn) must not happen
        // on the EDT that AnAction.actionPerformed runs on by default.
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                projectLock(project).withLock { decideAndOpen(project, path) }
            } catch (e: ProcessCanceledException) {
                throw e
            } catch (e: Exception) {
                thisLogger().warn("RtlumeWaveformOpener.openWaveform: failed to decide how to open $path", e)
            }
        }
    }

    private val LOCK_KEY = Key.create<ReentrantLock>("dev.rtlume.run.waveform.RtlumeWaveformOpener.lock")

    /** One lock per project, kept in the project's user data so it goes away with the project. */
    private fun projectLock(project: Project): ReentrantLock =
        (project as UserDataHolderEx).putUserDataIfAbsent(LOCK_KEY, ReentrantLock())

    /** Test seam: the per-project lock, so a test can assert it is released. */
    @TestOnly
    internal fun lockForTest(project: Project): ReentrantLock = projectLock(project)

    /** How long after a send the opener waits for the sentinel to reach DEAD; the next queued open then reads the right state. */
    @Volatile
    @TestOnly
    internal var postSendWaitMillis: Long = DEFAULT_POST_SEND_WAIT_MILLIS

    private const val DEFAULT_POST_SEND_WAIT_MILLIS = 500L

    private const val POLL_MILLIS = 10L

    /**
     * Returns early on DEAD, else after [postSendWaitMillis]. Bounded by a deadline. On an interrupt it restores the
     * interrupt flag and returns instead of throwing, so the caller's own work carries on.
     */
    private fun awaitSettled(sentinel: SlangWcpSentinel) {
        val deadline = System.nanoTime() + postSendWaitMillis * 1_000_000L
        while (sentinel.state != SlangWcpSentinel.State.DEAD) {
            val remainingMillis = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMillis <= 0) return
            try {
                Thread.sleep(minOf(POLL_MILLIS, remainingMillis))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun decideAndOpen(project: Project, path: String) {
        if (project.isDisposed) return

        val resolution = effectiveWcpCommand(project)
        val client = runningClient(project)
        val state = bridgeState(project)

        if (state == BridgeState.NONE) {
            decideLegacy(project, path, resolution, client)
            return
        }

        // This slang-server start went through the embedded viewer (M32 C2): the bridge state decides, and
        // RtlumeWaveformViewer.isAvailable is deliberately not consulted (the shim or the existing link takes over).
        // The first read only separates NONE from the rest. The verdict computation (dist check, host probe) takes
        // a while, so the state is read again afterwards and that value decides: the link may have broken meanwhile.
        // Whether the verdict can change the outcome for this state is asked of embeddedAction itself (no second
        // list of states to keep in sync); when it can't (BROKEN, STUCK), the dist check and host probe are skipped.
        val verdictMatters = embeddedAction(state, hasClient = true, verdict = EmbeddedEligibility.Verdict.ELIGIBLE) == EmbeddedAction.SEND
        val verdict = if (client != null && verdictMatters) embeddedVerdict(client, resolution) else null
        val action = embeddedAction(bridgeState(project), client != null, verdict)
        when (action) {
            EmbeddedAction.SEND -> {
                val sendClient = checkNotNull(client)
                // Asked once and only after embeddedAction said SEND: tryMarkSent has a side effect.
                val sentinel = wcpSentinel(sendClient)
                when (wcpGuard(sentinel)) {
                    WcpGuard.SEND -> sendOpenWaveform(project, sendClient, path, sentinel, resolution)
                    WcpGuard.LINK_LOST -> {
                        thisLogger().info("slang.openWaveform withheld: sentinel=LINK_LOST")
                        fallBack(project, path, resolution)
                        RtlumeLspNotifications.notifyEmbeddedWcpLinkLost(project)
                    }
                    WcpGuard.NOT_CONNECTED -> {
                        thisLogger().info("slang.openWaveform withheld: sentinel=NOT_CONNECTED")
                        fallBack(project, path, resolution)
                        RtlumeLspNotifications.notifyWaveformViewerNotConnected(project)
                    }
                }
            }
            EmbeddedAction.NO_CLIENT -> {
                fallBack(project, path, resolution)
                RtlumeLspNotifications.notifyNoRunningLspClientForWaveform(project)
            }
            EmbeddedAction.LINK_LOST -> {
                fallBack(project, path, resolution)
                RtlumeLspNotifications.notifyEmbeddedWcpLinkLost(project)
            }
            EmbeddedAction.FAILED -> {
                fallBack(project, path, resolution)
                RtlumeLspNotifications.notifyEmbeddedViewerFailedToStart(project)
            }
        }
    }

    internal enum class EmbeddedAction { SEND, NO_CLIENT, LINK_LOST, FAILED }

    /**
     * The decision when the bridge state is not NONE. Split out so it's testable without a platform.
     * Never SEND after the link broke (slang-server would abort) or while STUCK; NONE here means the launch was
     * cleared mid-way, which also never sends.
     */
    internal fun embeddedAction(
        state: BridgeState,
        hasClient: Boolean,
        verdict: EmbeddedEligibility.Verdict?,
    ): EmbeddedAction = when {
        !hasClient -> EmbeddedAction.NO_CLIENT
        state == BridgeState.BROKEN -> EmbeddedAction.LINK_LOST
        state == BridgeState.STUCK || state == BridgeState.NONE -> EmbeddedAction.FAILED
        verdict == EmbeddedEligibility.Verdict.ELIGIBLE -> EmbeddedAction.SEND
        else -> EmbeddedAction.FAILED
    }

    /** The behaviour from before the embedded viewer existed; the bridge has no launch for this slang-server start. */
    private fun decideLegacy(
        project: Project,
        path: String,
        resolution: RtlumeWcpCommandResolver.Resolution,
        client: LspClient?,
    ) {
        val available = resolution.unreadableConfigFile == null &&
            RtlumeWaveformViewer.isAvailable(resolution.wcpCommand, projectRootPath(project))

        // Asked at most once per open: tryMarkSent has a side effect.
        val sentinel = if (available && client != null) wcpSentinel(client) else null
        val guard = if (available && client != null) wcpGuard(sentinel) else null

        if (guard == WcpGuard.SEND) {
            sendOpenWaveform(project, checkNotNull(client), path, sentinel, resolution)
        } else {
            // Viewer unavailable, or unknown, or no running client to send to -
            // never send slang.openWaveform (spec 3: sending it would hang
            // slang-server).
            if (guard != null) thisLogger().info("slang.openWaveform withheld: sentinel=$guard")
            fallBack(project, path, resolution)
            when {
                client == null -> RtlumeLspNotifications.notifyNoRunningLspClientForWaveform(project)
                guard == WcpGuard.LINK_LOST -> RtlumeLspNotifications.notifyWaveformViewerLinkLost(project)
                guard == WcpGuard.NOT_CONNECTED -> RtlumeLspNotifications.notifyWaveformViewerNotConnected(project)
                else -> RtlumeLspNotifications.notifyWaveformViewerUnavailable(project, resolution.unreadableConfigFile)
            }
        }

        // The user opened a waveform on a runtime without JCEF: tell them once. Must not affect the result above.
        if (client != null && embeddedVerdict(client, resolution) == EmbeddedEligibility.Verdict.HOST_UNSUPPORTED) {
            RtlumeLspNotifications.notifyEmbeddedViewerUnsupported(project)
        }
    }

    internal sealed interface FallbackChoice {
        data class External(val viewerPath: String) : FallbackChoice
        data class Surfer(val surferPath: String) : FallbackChoice
        data object SystemDefault : FallbackChoice
    }

    /**
     * Order: configured external viewer, then `surfer <file>` when the effective wcpCommand's first token names
     * `surfer` and it resolves to an executable, then the system default. An unreadable config layer or a missing
     * resolution makes wcpCommand untrustworthy, so the surfer layer is skipped (same fail-safe as [decideLegacy]).
     * Braces in wcpCommand are not checked: the file is opened directly, no `{}` is involved.
     *
     * [fallBack] never lets an ordinary exception out of any layer: an external viewer or surfer failure falls back to
     * the system default, a system default failure is only logged, so the notification sent after it is not skipped.
     * Cancellation exceptions still propagate.
     */
    internal fun chooseFallback(
        externalViewerPath: String,
        resolution: RtlumeWcpCommandResolver.Resolution?,
        projectRoot: Path?,
        resolveExecutable: (wcpCommand: String, projectRoot: Path?) -> String?,
    ): FallbackChoice {
        if (externalViewerPath.isNotBlank()) return FallbackChoice.External(externalViewerPath)
        if (resolution == null || resolution.unreadableConfigFile != null) return FallbackChoice.SystemDefault
        val token = RtlumeWaveformViewer.firstToken(resolution.wcpCommand) ?: return FallbackChoice.SystemDefault
        if (File(token).name != "surfer") return FallbackChoice.SystemDefault
        val surferPath = try {
            resolveExecutable(resolution.wcpCommand, projectRoot)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            thisLogger().warn("RtlumeWaveformOpener.chooseFallback: surfer lookup failed, treating surfer as not found", e)
            null
        } ?: return FallbackChoice.SystemDefault
        return FallbackChoice.Surfer(surferPath)
    }

    /** Seam: replaces the PATH lookup of the surfer layer so tests don't depend on the machine's PATH. */
    @TestOnly
    @Volatile
    internal var testSurferResolver: ((String, Path?) -> String?)? = null

    private fun fallBack(project: Project, path: String, resolution: RtlumeWcpCommandResolver.Resolution) {
        val choice = chooseFallback(
            RtlumeSettings.getInstance().externalWaveformViewerPath,
            resolution,
            projectRootPath(project),
            testSurferResolver ?: RtlumeWaveformViewer::resolve,
        )
        when (choice) {
            is FallbackChoice.External -> try {
                fallback.openWithExternalViewer(path, choice.viewerPath)
            } catch (e: ProcessCanceledException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                thisLogger().warn("RtlumeWaveformOpener.fallBack: external viewer failed to start, using the system default", e)
                openSystemDefaultLogged(path)
            }
            is FallbackChoice.Surfer -> try {
                fallback.openWithSurfer(path, choice.surferPath)
            } catch (e: ProcessCanceledException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                thisLogger().warn("RtlumeWaveformOpener.fallBack: surfer failed to start, using the system default", e)
                openSystemDefaultLogged(path)
            }
            FallbackChoice.SystemDefault -> openSystemDefaultLogged(path)
        }
    }

    /** Last layer: a failure is only logged, so the notification the caller sends after [fallBack] is never skipped. */
    private fun openSystemDefaultLogged(path: String) {
        try {
            fallback.openWithSystemDefault(path)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            thisLogger().warn("RtlumeWaveformOpener.fallBack: system default failed to open the file", e)
        }
    }

    /** Null when the verdict could not be computed (not [EmbeddedEligibility.Verdict.ELIGIBLE], not HOST_UNSUPPORTED). */
    private fun embeddedVerdict(client: LspClient, resolution: RtlumeWcpCommandResolver.Resolution): EmbeddedEligibility.Verdict? =
        try {
            val darkfield = (client.descriptor as? RtlumeLspClientDescriptor)?.darkfield != null
            EmbeddedEligibility.evaluate(darkfield, resolution)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            thisLogger().warn("RtlumeWaveformOpener: embedded eligibility could not be computed", e)
            null
        } catch (e: LinkageError) {
            thisLogger().warn("RtlumeWaveformOpener: embedded eligibility could not be computed", e)
            null
        }

    private fun bridgeState(project: Project): BridgeState {
        testBridgeStateSource?.let { return it(project) }
        return project.getServiceIfCreated(RtlumeWcpBridgeService::class.java)?.bridge?.state ?: BridgeState.NONE
    }

    /** Test seam: replaces the bridge state read, so tests need no real bridge. */
    @Volatile
    @TestOnly
    var testBridgeStateSource: ((Project) -> BridgeState)? = null

    /** Outcome of the slang-server WCP sentinel gate (M33 S2a). */
    internal enum class WcpGuard { SEND, LINK_LOST, NOT_CONNECTED }

    /**
     * Null sentinel (Socket channel, tests) sends unconditionally. Otherwise [SlangWcpSentinel.tryMarkSent] decides;
     * it has a side effect (FRESH -> AWAITING), so call this once per open.
     */
    internal fun wcpGuard(sentinel: SlangWcpSentinel?): WcpGuard = when {
        sentinel == null -> WcpGuard.SEND
        sentinel.tryMarkSent() -> WcpGuard.SEND
        sentinel.state == SlangWcpSentinel.State.DEAD -> WcpGuard.LINK_LOST
        else -> WcpGuard.NOT_CONNECTED
    }

    internal fun wcpSentinel(client: LspClient): SlangWcpSentinel? {
        testWcpSentinelSource?.let { return it(client) }
        return (client.descriptor as? RtlumeLspClientDescriptor)?.wcpSentinel
    }

    /** Test seam: replaces the sentinel lookup, so tests can inject a sentinel into a Socket-channel fake server. */
    @Volatile
    @TestOnly
    var testWcpSentinelSource: ((LspClient) -> SlangWcpSentinel?)? = null

    /**
     * On a throw the request may already have reached slang-server, so the sentinel is deliberately not rolled back
     * from AWAITING (a second send could crash it); the file goes to the external program and the user is told.
     * The no-rollback only matters when the sentinel was FRESH before the send. If it was LINKED, it is still LINKED
     * after the throw and the next open is sent as usual, unless the stderr listener has meanwhile set the sentinel to
     * DEAD, in which case the next open takes LINK_LOST.
     */
    private fun sendOpenWaveform(
        project: Project,
        client: LspClient,
        path: String,
        sentinel: SlangWcpSentinel?,
        resolution: RtlumeWcpCommandResolver.Resolution,
    ) {
        val start = System.currentTimeMillis()
        try {
            val override = testSendOverride
            if (override != null) {
                override(path)
            } else {
                client.sendRequestSync(SEND_TIMEOUT_MILLIS) { languageServer ->
                    languageServer.workspaceService.executeCommand(ExecuteCommandParams("slang.openWaveform", listOf(path)))
                }
            }
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            thisLogger().warn("RtlumeWaveformOpener.openWaveform: slang.openWaveform failed", e)
            RtlumeLspNotifications.notifyWaveformRequestFailed(project)
            fallBack(project, path, resolution)
            return
        }
        // PLAN.md §4 M5c 第 1 輪冷讀 item 6: sendRequestSync returns `null` on a
        // genuine timeout (~/Developer/intellij-community
        // platform/lsp-impl/src/impl/LspRequestExecutorBase.kt's
        // awaitWithCheckCanceled) without throwing, so a timeout used to be
        // indistinguishable from a fast, legitimately-null response and only
        // ever reached the IDE log. Elapsed time close to the full timeout is
        // the only signal available here.
        if (timedOut(System.currentTimeMillis() - start, SEND_TIMEOUT_MILLIS)) {
            RtlumeLspNotifications.notifySlangServerMaybeStuck(project)
        }
        // Does not change this open's outcome: it only lets the next queued open read a settled sentinel.
        if (sentinel != null) awaitSettled(sentinel)
    }

    /**
     * Test seam: replaces the `sendRequestSync` call. An error response only makes the real call return null (it
     * never throws), and a dropped connection takes the full timeout, so a throwing send cannot be provoked through
     * the fake server.
     */
    @Volatile
    @TestOnly
    var testSendOverride: ((String) -> Unit)? = null

    /** Split out so it's testable without actually waiting [SEND_TIMEOUT_MILLIS]. */
    internal fun timedOut(elapsedMillis: Long, timeoutMillis: Int): Boolean = elapsedMillis >= timeoutMillis

    private fun runningClient(project: Project): LspClient? =
        LspClientManager.getInstance(project)
            .getClients(RtlumeLspIntegrationProvider::class.java)
            .firstOrNull { it.state == LspServerState.Running }

    /** slang-server's own cwd (spec 2/item 7: relative-with-`/` first tokens resolve against it, not PATH). */
    private fun projectRootPath(project: Project): Path? =
        runCatching { RtlumeProjectPaths.projectRoot(project)?.toNioPath() }.getOrNull()

    /** [RtlumeWcpCommandResolver.resolve] fed with the three real config files' text (spec 1). */
    internal fun effectiveWcpCommand(project: Project): RtlumeWcpCommandResolver.Resolution {
        val root = RtlumeProjectPaths.projectRoot(project)
        val workspaceText = root?.findFileByRelativePath(".slang/server.json")?.let(::readTextOrNull)
        val localText = root?.findFileByRelativePath(".slang/local/server.json")?.let(::readTextOrNull)
        val userText = homeDir?.let { readUserConfText(it) }
        return RtlumeWcpCommandResolver.resolve(workspaceText, userText, localText)
    }

    private fun readTextOrNull(file: com.intellij.openapi.vfs.VirtualFile): String? =
        runCatching { VfsUtilCore.loadText(file) }.getOrNull()

    private fun readUserConfText(home: String): String? {
        val file = Paths.get(home, ".slang", "server.json").toFile()
        return if (file.isFile) runCatching { file.readText() }.getOrNull() else null
    }

    /** Overridable in tests so `~/.slang/server.json` on the machine running the tests never leaks in (spec 1: "可注入... home 目錄"). */
    @TestOnly
    var homeDir: String? = System.getProperty("user.home")
}
