package dev.rtlume.lang

import com.intellij.codeInsight.template.TemplateActionContext
import com.intellij.codeInsight.template.TemplateContextType
import com.intellij.codeInsight.template.impl.TemplateContextTypes
import com.intellij.codeInsight.template.impl.TemplateManagerImpl
import com.intellij.codeInsight.template.impl.TemplateSettings
import dev.rtlume.RtlumePlatformTestCase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class RtlumeLiveTemplateTest : RtlumePlatformTestCase() {

    override fun setUp() {
        super.setUp()
        TemplateManagerImpl.setTemplateTesting(testRootDisposable)
    }

    /** Types [key] + Tab at the caret and returns the resulting document text. */
    private fun expand(fileName: String, before: String, key: String): String {
        myFixture.configureByText(fileName, before)
        myFixture.type("$key\t")
        // Finish any active template session so nothing leaks between tests.
        com.intellij.codeInsight.template.TemplateManager.getInstance(project)
            .getActiveTemplate(myFixture.editor)
            ?.let { TemplateManagerImpl.getTemplateState(myFixture.editor)?.gotoEnd(false) }
        return myFixture.editor.document.text
    }

    private fun assertExpands(file: String, key: String, vararg expected: String) {
        val text = expand(file, "<caret>", key)
        for (e in expected) assertTrue("'$key' in $file should contain '$e', got:\n$text", text.contains(e))
    }

    private fun assertNotExpands(file: String, before: String, key: String) {
        val text = expand(file, before, key)
        assertFalse("'$key' must not expand in $file, got:\n$text", text.contains("begin"))
    }

    fun `test aff expands in sv`() = assertExpands("a.sv", "aff", "always_ff", "negedge rst_n", "if (!rst_n)", "<=")
    fun `test fsm expands in sv`() = assertExpands("a.sv", "fsm", "typedef enum", "endcase", "state_d = state_q")
    fun `test mod expands to SV version in sv`() {
        assertExpands("a.sv", "mod", "endmodule", "logic")
        assertFalse(expand("a.sv", "<caret>", "mod").contains("wire"))
    }
    fun `test tb expands in sv`() = assertExpands("a.sv", "tb", "module tb_", "\$finish", "always #5")

    fun `test mod expands to Verilog version in v`() {
        val text = expand("a.v", "<caret>", "mod")
        assertTrue(text, text.contains("endmodule"))
        assertTrue(text, text.contains("wire") && text.contains("reg"))
        assertFalse(text, text.contains("logic"))
    }

    fun `test aff does not expand in v`() {
        val text = expand("a.v", "<caret>", "aff")
        assertFalse(text, text.contains("always_ff"))
    }

    fun `test svh and vh contexts hold`() {
        assertExpands("a.svh", "ac", "always_comb")
        assertExpands("a.vh", "alw", "always @(posedge clk)")
    }

    fun `test shared templates expand in both languages`() {
        assertExpands("a.sv", "ini", "initial begin")
        assertExpands("a.v", "ini", "initial begin")
    }

    fun `test no expansion inside comment`() = assertNotExpands("a.sv", "// <caret>", "alw")
    fun `test no expansion inside string`() = assertNotExpands("a.sv", "\"<caret>\"", "alw")

    fun `test alw expands right after a closed block comment`() =
        assertExpands2("a.sv", "/* c */<caret>", "alw", "always @(posedge clk)")

    fun `test alw does not expand inside a multi-line block comment`() {
        val text = expand("a.sv", "/* a\n b <caret>\n c */", "alw")
        assertFalse(text, text.contains("always @(posedge clk)"))
    }

    fun `test no expansion inside comment or string in v`() {
        for (before in listOf("// <caret>", "\"<caret>\"")) {
            val text = expand("a.v", before, "alw")
            assertFalse(text, text.contains("always @(posedge clk)"))
        }
    }

    private fun assertExpands2(file: String, before: String, key: String, expected: String) {
        val text = expand(file, before, key)
        assertTrue("'$key' should expand in $file, got:\n$text", text.contains(expected))
    }

    private fun applicable(fileName: String, key: String): List<String> {
        myFixture.configureByText(fileName, "<caret>")
        val ctx = TemplateActionContext.expanding(myFixture.file, myFixture.editor)
        return TemplateManagerImpl.listApplicableTemplates(ctx).filter { it.key == key }.map { it.groupName }
    }

    fun `test exactly one mod candidate per language`() {
        assertEquals(listOf("RTLume"), applicable("a.sv", "mod"))
        assertEquals(listOf("RTLume Verilog"), applicable("a.v", "mod"))
        assertEquals(emptyList<String>(), applicable("a.v", "ac"))
    }

    // ---- context unit tests ----

    private fun contextType(id: String): TemplateContextType {
        val cls = when (id) {
            "RTLUME_HDL" -> RtlumeHdlContextType::class.java
            "RTLUME_SV" -> RtlumeSvContextType::class.java
            else -> RtlumeVerilogContextType::class.java
        }
        return TemplateContextTypes.getByClass(cls)
    }

    private fun inContext(id: String, fileName: String, text: String): Boolean {
        myFixture.configureByText(fileName, text)
        val ctx = TemplateActionContext.expanding(myFixture.file, myFixture.editor)
        return contextType(id).isInContext(ctx)
    }

    fun `test context membership`() {
        assertTrue(inContext("RTLUME_HDL", "a.sv", "<caret>"))
        assertTrue(inContext("RTLUME_HDL", "a.v", "<caret>"))
        assertTrue(inContext("RTLUME_SV", "a.sv", "<caret>"))
        assertFalse(inContext("RTLUME_SV", "a.v", "<caret>"))
        assertTrue(inContext("RTLUME_VERILOG", "a.v", "<caret>"))
        assertFalse(inContext("RTLUME_VERILOG", "a.sv", "<caret>"))
    }

    fun `test contexts reject comment string and plain text`() {
        for (id in listOf("RTLUME_HDL", "RTLUME_SV", "RTLUME_VERILOG")) {
            assertFalse(id, inContext(id, "a.sv", "// <caret>"))
            assertFalse(id, inContext(id, "a.v", "// <caret>"))
            assertFalse(id, inContext(id, "a.sv", "\"<caret>\""))
            assertFalse(id, inContext(id, "a.txt", "<caret>"))
        }
    }

    fun `test context ids and base contexts`() {
        assertTrue(contextType("RTLUME_HDL").contextId == "RTLUME_HDL")
        assertTrue(contextType("RTLUME_SV").baseContextType === contextType("RTLUME_HDL"))
        assertTrue(contextType("RTLUME_VERILOG").baseContextType === contextType("RTLUME_HDL"))
        assertTrue(TemplateContextTypes.getAllContextTypes().any { it.contextId == "RTLUME_SV" })
    }

    fun `test templates are registered under RTLume group`() {
        val names = TemplateSettings.getInstance().templates.filter { it.groupName.startsWith("RTLume") }.map { it.key }
        assertTrue(names.toString(), names.containsAll(listOf("aff", "fsm", "mod", "tb", "alw", "beg")))
    }
}
