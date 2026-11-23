package dev.rtlume.run.waveform

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.OSProcessHandler
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import dev.rtlume.lsp.RtlumeLspClientDescriptor
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import dev.rtlume.lsp.RtlumeLspNotifications
import dev.rtlume.project.RtlumeProjectPaths
import dev.rtlume.run.waveform.embedded.BridgeState
import dev.rtlume.run.waveform.embedded.EmbeddedEligibility
import dev.rtlume.run.waveform.embedded.RtlumeWcpBridgeService
import dev.rtlume.settings.RtlumeSettings
import org.eclipse.lsp4j.ExecuteCommandParams
import org.jetbrains.annotations.TestOnly
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CancellationException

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
 */
object RtlumeWaveformOpener {

    /** How long the pooled-thread `slang.openWaveform` send may block before giving up (spec 3: "有 timeout，不阻塞 EDT"). */
    private const val SEND_TIMEOUT_MILLIS = 10_000

    /** Seam for fake-server/unit tests to observe the fallback without actually spawning a process or a file manager. */
    interface Fallback {
        fun openWithExternalViewer(path: String, viewerPath: String)
        fun openWithSystemDefault(path: String)
    }

    private object DefaultFallback : Fallback {
        override fun openWithExternalViewer(path: String, viewerPath: String) {
            // Fire-and-forget (spec 3): OSProcessHandler.startNotify doesn't
            // wait for the process, matching how GTKWave is opened for run
            // configurations (PLAN.md §4 M5 開工前偵察).
            OSProcessHandler(GeneralCommandLine(viewerPath, path)).startNotify()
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
                decideAndOpen(project, path)
            } catch (e: ProcessCanceledException) {
                throw e
            } catch (e: Exception) {
                thisLogger().warn("RtlumeWaveformOpener.openWaveform: failed to decide how to open $path", e)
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
            EmbeddedAction.SEND -> sendOpenWaveform(project, checkNotNull(client), path)
            EmbeddedAction.NO_CLIENT -> {
                fallBack(path)
                RtlumeLspNotifications.notifyNoRunningLspClientForWaveform(project)
            }
            EmbeddedAction.LINK_LOST -> {
                fallBack(path)
                RtlumeLspNotifications.notifyEmbeddedWcpLinkLost(project)
            }
            EmbeddedAction.FAILED -> {
                fallBack(path)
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

        if (available && client != null) {
            sendOpenWaveform(project, client, path)
        } else {
            // Viewer unavailable, or unknown, or no running client to send to -
            // never send slang.openWaveform (spec 3: sending it would hang
            // slang-server).
            fallBack(path)
            when {
                client == null -> RtlumeLspNotifications.notifyNoRunningLspClientForWaveform(project)
                else -> RtlumeLspNotifications.notifyWaveformViewerUnavailable(project, resolution.unreadableConfigFile)
            }
        }

        // The user opened a waveform on a runtime without JCEF: tell them once. Must not affect the result above.
        if (client != null && embeddedVerdict(client, resolution) == EmbeddedEligibility.Verdict.HOST_UNSUPPORTED) {
            RtlumeLspNotifications.notifyEmbeddedViewerUnsupported(project)
        }
    }

    private fun fallBack(path: String) {
        val externalViewerPath = RtlumeSettings.getInstance().externalWaveformViewerPath
        if (externalViewerPath.isNotBlank()) {
            fallback.openWithExternalViewer(path, externalViewerPath)
        } else {
            fallback.openWithSystemDefault(path)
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

    private fun sendOpenWaveform(project: Project, client: LspClient, path: String) {
        val start = System.currentTimeMillis()
        try {
            client.sendRequestSync(SEND_TIMEOUT_MILLIS) { languageServer ->
                languageServer.workspaceService.executeCommand(ExecuteCommandParams("slang.openWaveform", listOf(path)))
            }
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            thisLogger().warn("RtlumeWaveformOpener.openWaveform: slang.openWaveform failed", e)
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
    }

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
