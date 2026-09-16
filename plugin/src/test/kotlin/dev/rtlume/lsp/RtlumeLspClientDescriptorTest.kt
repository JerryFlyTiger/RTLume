package dev.rtlume.lsp

import com.intellij.platform.lsp.api.customization.LspFormattingCustomizer
import com.intellij.platform.lsp.api.customization.LspFormattingDisabled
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
}
