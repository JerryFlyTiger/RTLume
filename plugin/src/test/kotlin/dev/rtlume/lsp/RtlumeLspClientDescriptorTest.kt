package dev.rtlume.lsp

import com.intellij.platform.lsp.api.customization.LspFormattingCustomizer
import com.intellij.platform.lsp.api.customization.LspFormattingDisabled
import com.intellij.platform.lsp.api.customization.LspRenameSupport
import dev.rtlume.RtlumePlatformTestCase

/**
 * Compile-level / construction-level evidence for M0 checklist items that
 * don't require a running slang-server process (see RtlumeLspIntegrationTest
 * for the process-level checks).
 */
class RtlumeLspClientDescriptorTest : RtlumePlatformTestCase() {

    fun testSupportsSystemVerilogAndVerilogExtensions() {
        val svFile = myFixture.configureByText("top.sv", "module top; endmodule").virtualFile
        val vFile = myFixture.configureByText("top.v", "module top; endmodule").virtualFile
        val txtFile = myFixture.configureByText("notes.txt", "not verilog").virtualFile

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        assertTrue(descriptor.isSupportedFile(svFile))
        assertTrue(descriptor.isSupportedFile(vFile))
        assertFalse(descriptor.isSupportedFile(txtFile))
    }

    fun testCommandLineUsesConfiguredServerPath() {
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val commandLine = descriptor.createCommandLine()
        assertEquals("slang-server", commandLine.exePath)
    }

    /**
     * M0 checklist item 4: individual LSP features can be turned off via
     * LspCustomization. We disable formatting because verible-verilog-format
     * owns it (PLAN.md §2), not slang-server.
     */
    fun testFormattingIsDisabledInFavorOfVerible() {
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val customizer: LspFormattingCustomizer = descriptor.lspCustomization.formattingCustomizer
        assertSame(LspFormattingDisabled, customizer)
    }

    /**
     * PLAN.md §4 M2 spec 3: rename is opt-in per-language by default
     * ([LspRenameSupport.shouldRunRename] only returns true for TEXT/textmate),
     * so RTLume files must explicitly opt in.
     */
    fun testShouldRunRenameIsTrueForRtlumeFilesOnly() {
        val svFile = myFixture.configureByText("top.sv", "module top; endmodule")
        val txtFile = myFixture.configureByText("notes.txt", "not verilog")

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val renameCustomizer = descriptor.lspCustomization.renameCustomizer as LspRenameSupport
        assertTrue(renameCustomizer.shouldRunRename(svFile))
        assertFalse(renameCustomizer.shouldRunRename(txtFile))
    }

    /**
     * PLAN.md §4 M2 spec 3: only IDENTIFIER/ESCAPED_IDENTIFIER tokens are
     * renameable - keywords, macros, system tasks, comments, strings must
     * all return null. This is also the fallback range slang-server v0.3.0
     * actually uses, since it doesn't support `textDocument/prepareRename`
     * (PLAN.md §4 M2 開工前偵察).
     */
    fun testGetRenameableRangeAtOffsetOnlyAcceptsIdentifiers() {
        val svFile = myFixture.configureByText("top.sv", "module top;\n  wire foo;\nendmodule\n")
        val document = com.intellij.psi.PsiDocumentManager.getInstance(project).getDocument(svFile)!!

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val renameCustomizer = descriptor.lspCustomization.renameCustomizer as LspRenameSupport

        val identifierOffset = svFile.text.indexOf("foo") + 1
        val identifierRange = renameCustomizer.getRenameableRangeAtOffset(document, identifierOffset)
        assertEquals(com.intellij.openapi.util.TextRange(svFile.text.indexOf("foo"), svFile.text.indexOf("foo") + 3), identifierRange)

        val keywordOffset = svFile.text.indexOf("module") + 1
        assertNull(renameCustomizer.getRenameableRangeAtOffset(document, keywordOffset))
    }

    /**
     * PLAN.md §4 M2 spec 4: `.vh`/`.svh` diagnostics are dropped entirely
     * (no compilation context, all false positives - PLAN.md §4 M2 開工前偵察);
     * other RTLume files use the platform default (always ask).
     */
    fun testShouldAskServerForDiagnosticsIsFalseOnlyForHeaderFiles() {
        val svFile = myFixture.configureByText("top.sv", "module top; endmodule").virtualFile
        val svhFile = myFixture.configureByText("top.svh", "module top; endmodule").virtualFile
        val vhFile = myFixture.configureByText("top.vh", "module top; endmodule").virtualFile

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val diagnosticsCustomizer = descriptor.lspCustomization.diagnosticsCustomizer as com.intellij.platform.lsp.api.customization.LspDiagnosticsSupport
        assertTrue(diagnosticsCustomizer.shouldAskServerForDiagnostics(svFile))
        assertFalse(diagnosticsCustomizer.shouldAskServerForDiagnostics(svhFile))
        assertFalse(diagnosticsCustomizer.shouldAskServerForDiagnostics(vhFile))
    }
}
