package dev.rtlume.lsp

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.platform.lsp.api.LspIntegrationProvider
import com.intellij.platform.lsp.api.lsWidget.LspClientWidgetItem
import dev.rtlume.lang.RtlumeIcons
import dev.rtlume.lang.isRtlumeFile
import dev.rtlume.settings.RtlumeSettingsConfigurable
import org.jetbrains.annotations.TestOnly

/**
 * Wires slang-server into the built-in LSP client for our file types
 * (PLAN.md §4 M2).
 */
class RtlumeLspIntegrationProvider : LspIntegrationProvider {

    override fun fileOpened(
        project: Project,
        file: VirtualFile,
        clientStarter: LspIntegrationProvider.LspClientStarter,
    ) {
        if (!isRtlumeFile(file)) return
        notifyIfAnyClientShutDownUnexpectedly(project)

        val factory = testDescriptorFactory
        if (factory != null) {
            clientStarter.ensureClientStarted(factory(project))
            return
        }

        // Spec 2 (PLAN.md §4 M2): resolve the path *before* starting a client.
        // A missing/non-executable server must never fail silently.
        when (val resolution = RtlumeServerPathResolver.resolve()) {
            is RtlumeServerPathResolver.Resolution.Found ->
                clientStarter.ensureClientStarted(RtlumeLspClientDescriptor(project, resolution.path))
            is RtlumeServerPathResolver.Resolution.NotFound ->
                RtlumeLspNotifications.notifyServerNotFound(project, resolution.configuredPath)
        }
    }

    override fun createWidgetItem(lspClient: LspClient, currentFile: VirtualFile?): LspClientWidgetItem =
        LspClientWidgetItem(lspClient, currentFile, RtlumeIcons.FILE, RtlumeSettingsConfigurable::class.java)

    /**
     * A client can shut down after startup (crash, `slang-server` killed
     * externally, ...) with no user-visible signal from the platform other
     * than a log line (PLAN.md §4 M2 開工前偵察). There's no *public* push
     * notification for this: `LspClientManagerListener` exists but is
     * `@ApiStatus.Internal` (verified the hard way - `verifyPlugin` fails
     * on it), so this checks already-running clients' public [LspClient.state]
     * on every [fileOpened] instead of subscribing to state changes. That
     * means the notification can lag until the next RTLume file is opened
     * rather than firing the instant the server dies, which is an accepted
     * trade-off for staying off internal API.
     */
    private fun notifyIfAnyClientShutDownUnexpectedly(project: Project) {
        val hasUnexpectedShutdown = LspClientManager.getInstance(project)
            .getClients(RtlumeLspIntegrationProvider::class.java)
            .any { it.state == LspServerState.ShutdownUnexpectedly }
        if (hasUnexpectedShutdown) {
            RtlumeLspNotifications.notifyServerShutdownUnexpectedly(project)
        }
    }

    companion object {
        /** Resolved from PATH by default; see [RtlumeServerPathResolver]. */
        const val SLANG_SERVER_COMMAND = "slang-server"

        /**
         * Test-only seam (PLAN.md §4 M2 design notes): lets integration tests
         * inject a [RtlumeLspClientDescriptor] pointed at an in-process fake
         * lsp4j server over a socket, while still going through this exact
         * production [fileOpened] path (isSupportedFile, lspCustomization).
         * Reset to null in test tearDown.
         */
        @Volatile
        @TestOnly
        var testDescriptorFactory: ((Project) -> RtlumeLspClientDescriptor)? = null
    }
}
