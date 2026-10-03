package dev.rtlume.lsp

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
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

        val factory = testDescriptorFactory
        if (factory != null) {
            clientStarter.ensureClientStarted(factory(project))
            return
        }

        // Spec 2 (PLAN.md §4 M2): resolve the path *before* starting a client.
        // A missing/non-executable server must never fail silently.
        when (val resolution = RtlumeServerPathResolver.resolve()) {
            is RtlumeServerPathResolver.Resolution.Found -> startWithOptionalDarkfield(project, resolution.path, clientStarter)
            is RtlumeServerPathResolver.Resolution.NotFound ->
                RtlumeLspNotifications.notifyServerNotFound(project, resolution.configuredPath)
        }
    }

    /**
     * Darkfield (PLAN.md M12 D13) is opt-in: a bad Darkfield setting notifies
     * and starts nothing, it never falls back to plain slang-server.
     */
    private fun startWithOptionalDarkfield(
        project: Project,
        serverPath: String,
        clientStarter: LspIntegrationProvider.LspClientStarter,
    ) {
        when (val darkfield = RtlumeDarkfieldPathResolver.resolve()) {
            is RtlumeDarkfieldPathResolver.Resolution.Disabled ->
                clientStarter.ensureClientStarted(RtlumeLspClientDescriptor(project, serverPath))
            is RtlumeDarkfieldPathResolver.Resolution.Found ->
                clientStarter.ensureClientStarted(RtlumeLspClientDescriptor(project, serverPath, darkfield = darkfield))
            is RtlumeDarkfieldPathResolver.Resolution.NotFound ->
                RtlumeLspNotifications.notifyDarkfieldNotFound(project, darkfield.field, darkfield.configuredValue)
        }
    }

    override fun createWidgetItem(lspClient: LspClient, currentFile: VirtualFile?): LspClientWidgetItem =
        LspClientWidgetItem(lspClient, currentFile, RtlumeIcons.FILE, RtlumeSettingsConfigurable::class.java)

    companion object {
        /** Resolved from the configured path, then the copy bundled with this plugin, then PATH (PLAN.md §4 D10); see [RtlumeServerPathResolver]. */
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
