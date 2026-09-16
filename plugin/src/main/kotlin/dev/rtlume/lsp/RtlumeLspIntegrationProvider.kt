package dev.rtlume.lsp

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspIntegrationProvider
import dev.rtlume.lang.isRtlumeFile

/**
 * M0 spike (PLAN.md §4 M0): wires slang-server into the built-in LSP client
 * for our file types. Settings (server path, per-project config) land in M2.
 */
class RtlumeLspIntegrationProvider : LspIntegrationProvider {

    override fun fileOpened(
        project: Project,
        file: VirtualFile,
        clientStarter: LspIntegrationProvider.LspClientStarter,
    ) {
        if (!isRtlumeFile(file)) return
        clientStarter.ensureClientStarted(RtlumeLspClientDescriptor(project, SLANG_SERVER_COMMAND))
    }

    companion object {
        /** Resolved from PATH for now; a Settings page lands in M2. */
        const val SLANG_SERVER_COMMAND = "slang-server"
    }
}
