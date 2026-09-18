package dev.rtlume.project

import com.intellij.openapi.project.Project
import com.intellij.platform.lsp.api.LspClient
import dev.rtlume.hierarchy.RtlumeHierarchyRefreshListener
import dev.rtlume.lsp.RtlumeLspNotifications
import org.eclipse.lsp4j.ExecuteCommandParams
import org.jetbrains.annotations.TestOnly
import java.io.File

/**
 * Sends the project's compilation source (PLAN.md §4 M3a spec 2) to a
 * running slang-server client via `workspace/executeCommand`
 * (`slang.setBuildFile` / `slang.setTopLevel`). Never restarts the server -
 * every entry point here is only ever called against an already-`Running`
 * [LspClient].
 */
object RtlumeCompilationSourceSync {

    /**
     * (a) called once per server initialize (PLAN.md §4 M3a spec 2a). `NONE`
     * is skipped: a freshly-started server is already in the shallow
     * "explore" mode `NONE` corresponds to, so there's nothing to send.
     */
    fun onServerInitialized(project: Project, client: LspClient) = send(project, client, sendNoneAsClear = false)

    /** (b) called from the project settings page's Apply, when the compilation source changed (PLAN.md §4 M3a spec 2b). */
    fun onApply(project: Project, client: LspClient) = send(project, client, sendNoneAsClear = true)

    /**
     * (c) re-sends `slang.setTopLevel` after a `.slang/**/*.json` change
     * while in `TOP_FILE` mode (PLAN.md §4 M3a spec 4): works around the
     * confirmed slang-server v0.3.0 bug where any config reload silently
     * clears the top file (`loadConfig()` falls back to `setExplore()`
     * whenever the reloaded config has no `build` - `SlangServer.cpp:718-724`
     * - regardless of whether a top file, not a build file, was active). A
     * no-op for the other two compilation sources. Always re-sends when in
     * `TOP_FILE` mode - the caller ([dev.rtlume.project.RtlumeTopFileReloadListener])
     * already filtered to relevant file events, and slang-server's reload
     * has no cheaper way to ask "did you actually clear it".
     */
    fun resendTopFileAfterConfigReload(project: Project, client: LspClient) {
        val settings = RtlumeProjectSettings.getInstance(project)
        if (settings.compilationSource != RtlumeCompilationSource.TOP_FILE) return
        sendPathCommand(project, client, "slang.setTopLevel", settings.topFile)
    }

    private fun send(project: Project, client: LspClient, sendNoneAsClear: Boolean) {
        val settings = RtlumeProjectSettings.getInstance(project)
        when (settings.compilationSource) {
            RtlumeCompilationSource.NONE -> if (sendNoneAsClear) sendCommand(project, client, "slang.setBuildFile", "")
            RtlumeCompilationSource.BUILD_FILE -> sendPathCommand(project, client, "slang.setBuildFile", settings.buildFile)
            RtlumeCompilationSource.TOP_FILE -> sendPathCommand(project, client, "slang.setTopLevel", settings.topFile)
        }
    }

    /**
     * PLAN.md §4 M3a spec 2: checks the file exists first and notifies
     * instead of sending when it doesn't - a missing path is otherwise a
     * silent no-op (slang-server only reports it via `window/showMessage`,
     * which the built-in LSP API can't intercept - PLAN.md §4 M2 開工前偵察).
     */
    private fun sendPathCommand(project: Project, client: LspClient, command: String, storedPath: String) {
        if (storedPath.isBlank()) return
        val absolutePath = RtlumeProjectPaths.toAbsolutePath(project, storedPath)
        if (!File(absolutePath).isFile) {
            RtlumeLspNotifications.notifyCompilationSourceFileMissing(project, absolutePath)
            return
        }
        sendCommand(project, client, command, absolutePath)
    }

    /**
     * PLAN.md §4 M6 spec 5: the tool window refreshes itself after this
     * class sends a new compilation source (`serverInitialized` / Apply /
     * the M3a top-file re-send), via this project-level message bus topic -
     * it doesn't know or care whether a hierarchy tool window is even open.
     */
    private fun sendCommand(project: Project, client: LspClient, command: String, path: String) {
        val start = System.currentTimeMillis()
        client.sendRequestSync(10_000) { languageServer ->
            languageServer.workspaceService.executeCommand(ExecuteCommandParams(command, listOf(path)))
        }
        lastSendCommandDurationMillis = System.currentTimeMillis() - start
        if (!project.isDisposed) {
            project.messageBus.syncPublisher(RtlumeHierarchyRefreshListener.TOPIC).hierarchyMightHaveChanged()
        }
    }

    /**
     * [TestOnly] seam: how long the most recent [sendCommand] blocked its
     * caller's thread. Used by `RtlumeSelfDeadlockRegressionTest` to prove
     * `serverInitialized` no longer self-deadlocks (第 1 輪冷讀 item 1) -
     * called from lsp4j's read-dispatch thread, [sendCommand] used to be
     * unable to ever observe its own response and so always paid the full
     * 10s `sendRequestSync` timeout; from a pooled thread it completes as
     * soon as the fake/real server responds.
     */
    @Volatile
    @TestOnly
    var lastSendCommandDurationMillis: Long = -1
        private set
}
