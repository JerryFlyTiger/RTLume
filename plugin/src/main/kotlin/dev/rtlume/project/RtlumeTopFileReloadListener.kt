package dev.rtlume.project

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vfs.AsyncFileListener
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.serviceContainer.AlreadyDisposedException
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import org.jetbrains.annotations.TestOnly

/**
 * PLAN.md §4 M3a spec 4: works around a confirmed slang-server v0.3.0 bug -
 * any `.slang/**/*.json` change reloads config, and that reload silently
 * clears an active top file even though only a *build* file is meant to
 * fall back to explore mode (slang-server `SlangServer::loadConfig(config,
 * forceIndexing)` calls `setExplore()` whenever the reloaded config has no
 * `build`, with no check for an active top file -
 * `~/Developer/slang-server` `src/SlangServer.cpp:718-724`). This includes
 * changes RTLume itself makes ([RtlumePersonalDefinesWriter]) as well as any
 * other edit to `.slang/**/*.json`.
 *
 * **Ordering, and why this uses a delay, not a happens-before guarantee.**
 * PLAN.md §4 M3a spec 4 asks for the re-send to be ordered strictly after
 * the platform's own `workspace/didChangeWatchedFiles` forwarding for the
 * same file event. Investigation found no platform hook that provides that
 * as a hard guarantee:
 * - The platform forwards file events via `LspFileListener.afterVfsChange`
 *   -> `ApplicationManager.getApplication().executeOnPooledThread { ...
 *   client.watchedFiles.processFileEvents(...) }` (`~/Developer/intellij-community`
 *   `platform/lsp-impl/src/impl/platformListeners/LspFileListener.kt:96-136`),
 *   i.e. queued onto the *shared, multi-threaded* application pool
 *   (`AppExecutorUtil.getAppExecutorService()`), not run synchronously.
 * - This class is registered as a `vfs.asyncListener` ordered `after
 *   LspFileListener` (plugin.xml), so its own [afterVfsChange] does run
 *   after `LspFileListener`'s *on the write-action thread* - but the actual
 *   sends happen later, each on its own pooled-thread task. Two separate
 *   tasks submitted moments apart to a multi-threaded pool are not
 *   guaranteed to *finish* (or even start) in submission order.
 * - **This was verified empirically, not just theoretically**: an earlier
 *   version of this class sent its re-send immediately from
 *   `executeOnPooledThread`, with no delay, relying on "submitted after ->
 *   sent after". Against the real slang-server
 *   ([RtlumeRealServerTopFileBugTest]), the re-send's own
 *   `workspace/executeCommand` request reliably *won* the race and reached
 *   slang-server *before* the platform's `workspace/didChangeWatchedFiles`
 *   for the very same file write - both were logged within single-digit
 *   milliseconds of each other, in the wrong order. The re-send then got
 *   wiped out by the config reload that arrived microseconds later, and
 *   `slang.getScopes` never recovered.
 *
 * The fix is a short fixed delay ([RESEND_DELAY_MILLIS]) before re-sending,
 * comfortably larger than the observed sub-10ms race window and than the
 * platform's own dispatch/glob-matching overhead for a single file event.
 * This is a practical mitigation, not a proof - [RtlumeRealServerTopFileBugTest]
 * is what actually demonstrates it resolves the bug against the real
 * server, and is the thing to re-run if this ever needs revisiting (e.g. a
 * slower or more loaded test/CI machine).
 */
internal class RtlumeTopFileReloadListener : AsyncFileListener {

    override fun prepareChange(events: List<VFileEvent>): AsyncFileListener.ChangeApplier? {
        val relevantPaths = events.filter { it.isRelevantConfigEvent() }.map { it.path }
        if (relevantPaths.isEmpty()) return null
        return object : AsyncFileListener.ChangeApplier {
            override fun afterVfsChange() {
                if (!resendEnabled) return
                scheduleResend(relevantPaths)
            }
        }
    }

    /**
     * Coalesces bursts of `.slang/**/*.json` changes into a single resend
     * pass (item 6): [pendingPaths] accumulates every relevant path that
     * arrives, and at most one delayed task is ever outstanding at a time
     * ([resendScheduled]) - a second change arriving while the first is
     * still waiting out [RESEND_DELAY_MILLIS] is folded into the same
     * pending task instead of scheduling a second one. "Add path(s) and
     * decide whether to schedule" and "drain the paths and clear the
     * scheduled flag" are each done under [pendingPathsLock] so a path
     * arriving between those two steps is never dropped. The 500ms delay
     * semantics from the class KDoc are unchanged either way.
     */
    private fun scheduleResend(paths: List<String>) {
        synchronized(pendingPathsLock) {
            pendingPaths.addAll(paths)
            if (resendScheduled) return
            resendScheduled = true
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            Thread.sleep(RESEND_DELAY_MILLIS)
            val paths = synchronized(pendingPathsLock) {
                resendScheduled = false
                pendingPaths.toList().also { pendingPaths.clear() }
            }
            resend(paths)
        }
    }

    /**
     * Only resends to projects the changed file is actually under (item 5) -
     * without this, opening two projects at once and touching one project's
     * `.slang/**/*.json` would also re-send `slang.setTopLevel` to every
     * *other* open project's client, regardless of whether it's even in
     * `TOP_FILE` mode for an unrelated file.
     *
     * Each project's resend is wrapped in its own try/catch (item 9): a
     * disposed project throwing (e.g. `AlreadyDisposedException` from a
     * service lookup) must not abort the loop and skip resending to the
     * other, still-live projects. `AlreadyDisposedException` is a
     * [ProcessCanceledException] subclass, so it is caught first and skips
     * only this project; any other cancellation is still rethrown.
     */
    private fun resend(paths: List<String>) {
        for (project in ProjectManager.getInstance().openProjects) {
            if (project.isDisposed) continue
            try {
                val root = RtlumeProjectPaths.projectRoot(project)?.path ?: continue
                if (paths.none { isUnderProjectRoot(it, root) }) continue
                for (client in LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)) {
                    RtlumeCompilationSourceSync.resendTopFileAfterConfigReload(project, client)
                }
            } catch (_: AlreadyDisposedException) {
                continue
            } catch (e: ProcessCanceledException) {
                throw e
            } catch (e: Exception) {
                thisLogger().warn("Resend of setTopLevel after a .slang/**/*.json change failed for project \"${project.name}\"", e)
            }
        }
    }

    /**
     * `true` only for a [path] strictly inside [root] - `root` itself, an
     * unrelated root, and a sibling directory that merely shares `root` as a
     * string prefix (e.g. `/foo` vs `/foobar`) must all be `false`, hence the
     * trailing `/` in the comparison rather than a plain `startsWith(root)`.
     */
    internal fun isUnderProjectRoot(path: String, root: String): Boolean = path.startsWith("$root/")

    /** Only [LocalFileSystem] events are forwarded to the server (item 8, matching `LspFileListener.kt:34`). */
    private fun VFileEvent.isRelevantConfigEvent(): Boolean {
        if (fileSystem !is LocalFileSystem) return false
        if (this !is VFileContentChangeEvent && this !is VFileCreateEvent) return false
        return path.endsWith(".json", ignoreCase = true) && path.contains("/.slang/")
    }

    companion object {
        /** See class KDoc "Ordering, and why this uses a delay". */
        private const val RESEND_DELAY_MILLIS = 500L

        /** Guards [pendingPaths] and [resendScheduled] together - see [scheduleResend]. */
        private val pendingPathsLock = Any()

        /** Guarded by [pendingPathsLock] - see [scheduleResend]. */
        private val pendingPaths = mutableListOf<String>()

        /** `true` while a coalesced resend task is already scheduled. Guarded by [pendingPathsLock] - see [scheduleResend]. */
        private var resendScheduled = false

        /**
         * [TestOnly] seam: [RtlumeRealServerTopFileBugTest] first disables
         * the re-send to prove the bug is real (getScopes goes empty),
         * then re-enables it to prove the re-send fixes it.
         */
        @Volatile
        @TestOnly
        var resendEnabled: Boolean = true
    }
}
