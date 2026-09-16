package dev.rtlume.lsp

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.ProjectWideLspClientDescriptor
import com.intellij.platform.lsp.api.customization.LspCustomization
import com.intellij.platform.lsp.api.customization.LspFormattingDisabled
import dev.rtlume.lang.isRtlumeFile

/**
 * M0 spike: starts slang-server over stdio for the whole project.
 *
 * `serverPath` is resolved from PATH for now; a Settings page to configure
 * it explicitly is M2 work (PLAN.md §4 M2).
 */
class RtlumeLspClientDescriptor(
    project: Project,
    private val serverPath: String,
) : ProjectWideLspClientDescriptor(project, "RTLume (slang-server)") {

    override fun isSupportedFile(file: VirtualFile): Boolean = isRtlumeFile(file)

    /**
     * slang-server resolves relative paths in a `.f` build file (and config
     * discovery like `.slang/server.json`) against its own process working
     * directory, not against the `.f` file's directory or the LSP
     * workspace root URI (verified empirically: with a mismatched process
     * cwd, `slang.setBuildFile` fails with "'design.sv': No such file or
     * directory" even though the `.f` file itself and the referenced
     * `.sv` file are found fine). Without this, `createCommandLine()`
     * would inherit the IDE process's own cwd, which has nothing to do
     * with the project.
     */
    override fun createCommandLine(): GeneralCommandLine =
        GeneralCommandLine(serverPath).withWorkDirectory(roots.firstOrNull()?.path)

    /**
     * Formatting stays owned by verible-verilog-format (PLAN.md §2 功能歸屬表:
     * slang-server has no formatter yet, and we want exactly one formatter
     * wired in even after it grows one). This is the individual-feature-off
     * mechanism required by M0's LSP API spike checklist.
     */
    override val lspCustomization: LspCustomization = RtlumeLspCustomization

    private object RtlumeLspCustomization : LspCustomization() {
        override val formattingCustomizer = LspFormattingDisabled
    }
}
