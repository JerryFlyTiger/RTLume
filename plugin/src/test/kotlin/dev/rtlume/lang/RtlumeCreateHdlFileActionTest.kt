package dev.rtlume.lang

import com.intellij.ide.fileTemplates.FileTemplateManager
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.ide.actions.CreateFileFromTemplateDialog
import com.intellij.openapi.ui.InputValidator
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiFile
import dev.rtlume.RtlumePlatformTestCase
import java.lang.reflect.Proxy

class RtlumeCreateHdlFileActionTest : RtlumePlatformTestCase() {

    private val expectedExt = mapOf(
        "SV Module" to "sv", "SV Interface" to "sv", "SV Package" to "sv",
        "SV Testbench" to "sv", "Verilog Module" to "v",
    )

    private val action = RtlumeCreateHdlFileAction()

    private fun hdlDir(): PsiDirectory =
        myFixture.psiManager.findDirectory(myFixture.tempDirFixture.findOrCreateDir("hdl"))!!

    /** Goes through the action's own createFile, i.e. what the dialog's OK button calls. */
    private fun create(template: String, name: String, dir: PsiDirectory = hdlDir()): PsiFile =
        action.createFile(name, template, dir)!!

    private class DialogCalls {
        var title: String? = null
        var validator: InputValidator? = null
        val kinds = mutableListOf<Pair<String, String>>() // label to template name
    }

    /** Fake CreateFileFromTemplateDialog.Builder recording what buildDialog configures. */
    private fun recordDialog(): DialogCalls {
        val calls = DialogCalls()
        lateinit var proxy: CreateFileFromTemplateDialog.Builder
        proxy = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(CreateFileFromTemplateDialog.Builder::class.java),
        ) { _, method, args ->
            when (method.name) {
                "setTitle" -> calls.title = args[0] as String
                "setValidator" -> calls.validator = args[0] as InputValidator?
                "addKind" -> calls.kinds += (args[0] as String) to (args[2] as String)
                "setDefaultText", "setDialogOwner" -> {}
                else -> error("unexpected Builder call: ${method.name}")
            }
            proxy
        } as CreateFileFromTemplateDialog.Builder
        action.buildDialog(project, hdlDir(), proxy)
        return calls
    }

    fun `test all five templates are registered in the platform`() {
        val registered = FileTemplateManager.getInstance(project).internalTemplates.map { it.name }.toSet()
        assertTrue("registered: $registered", registered.containsAll(expectedExt.keys))
    }

    fun `test action class is registered in plugin xml`() {
        val a = ActionManager.getInstance().getAction("dev.rtlume.lang.RtlumeCreateHdlFile")
        assertTrue("was $a", a is RtlumeCreateHdlFileAction)
    }

    fun `test buildDialog maps labels to templates in spec order and sets validator`() {
        val calls = recordDialog()
        assertEquals(
            listOf(
                "SV Module" to "SV Module", "SV Interface" to "SV Interface", "SV Package" to "SV Package",
                "SV Testbench" to "SV Testbench", "Verilog Module" to "Verilog Module",
            ),
            calls.kinds,
        )
        assertNotNull("title", calls.title)
        assertNotNull("validator must be set", calls.validator)
        assertFalse(calls.validator!!.checkInput("foo.sv"))
        assertTrue(calls.validator!!.checkInput("foo"))
    }

    fun `test getActionName`() {
        assertEquals("Creating cnt", action.getActionName(hdlDir(), "cnt", "SV Module"))
    }

    fun `test name validator rejects bad names`() {
        val v = RtlumeCreateHdlFileAction.NameValidator
        for (bad in listOf("foo.sv", "foo.svh", "foo.v", "foo.vh", "my-mod", "a b", "9lives", "", "a//b", "a/9b", "rtl/")) {
            assertFalse("'$bad' should be rejected", v.checkInput(bad))
            // The New popup only asks canClose (CreateFileFromTemplateDialog.setApplyAction).
            assertFalse("'$bad' should not close the dialog", v.canClose(bad))
            assertNotNull("'$bad' needs an error text", v.getErrorText(bad))
        }
        assertTrue(v.getErrorText("foo.sv")!!.contains("extension"))
    }

    fun `test name validator accepts good names`() {
        val v = RtlumeCreateHdlFileAction.NameValidator
        for (good in listOf("cnt", "rtl/sub/cnt", "_x\$1")) {
            assertTrue("'$good' should be accepted", v.checkInput(good))
            assertNull(v.getErrorText(good))
            assertTrue(v.canClose(good))
        }
    }

    fun `test created files have right extension, file type and name`() {
        for ((tpl, ext) in expectedExt) {
            val unit = "unit_" + tpl.replace(' ', '_').lowercase()
            val file = create(tpl, unit)
            val expectedName = if (tpl == "SV Testbench") "tb_$unit.$ext" else "$unit.$ext"
            assertEquals(tpl, expectedName, file.name)
            val expectedType = if (ext == "sv") SystemVerilogFileType else VerilogFileType
            assertEquals(tpl, expectedType, file.fileType)
            assertTrue(tpl, file.text.contains(unit))
            assertFalse(tpl + ": NAME placeholder left over:\n" + file.text, file.text.contains("\${NAME}"))
        }
    }

    fun `test content kind and terminator per template`() {
        data class Case(val tpl: String, val name: String, val head: String, val end: String)
        val cases = listOf(
            Case("SV Module", "k_sv_mod", "module k_sv_mod", "endmodule"),
            Case("Verilog Module", "k_v_mod", "module k_v_mod", "endmodule"),
            Case("SV Interface", "k_intf", "interface k_intf", "endinterface"),
            Case("SV Package", "k_pkg", "package k_pkg", "endpackage"),
            Case("SV Testbench", "k_tb", "module tb_k_tb;", "endmodule"),
        )
        for (c in cases) {
            val text = create(c.tpl, c.name).text.trim()
            assertTrue("${c.tpl}: should start with '${c.head}':\n$text", text.startsWith(c.head))
            assertTrue("${c.tpl}: should end with '${c.end}':\n$text", text.endsWith(c.end))
        }
    }

    fun `test testbench gets tb prefix`() {
        val file = create("SV Testbench", "counter")
        assertEquals("tb_counter.sv", file.name)
        assertTrue(file.text, file.text.contains("module tb_counter;"))
    }

    fun `test testbench in subdirectory prefixes only the last segment`() {
        val file = create("SV Testbench", "rtl/cnt")
        assertEquals("tb_cnt.sv", file.name)
        assertEquals("rtl", file.parent!!.name)
        assertEquals("hdl", file.parent!!.parent!!.name)
        assertTrue(file.text, file.text.contains("module tb_cnt;"))
    }

    fun `test testbench name already prefixed is not prefixed twice`() {
        val file = create("SV Testbench", "tb_cnt")
        assertEquals("tb_cnt.sv", file.name)
        assertTrue(file.text, file.text.contains("module tb_cnt;"))
    }

    fun `test non testbench names are not prefixed`() {
        assertEquals("cnt.sv", create("SV Module", "cnt").name)
    }

    fun `test testbench keeps literal dollar finish`() {
        val text = create("SV Testbench", "tbx").text
        assertTrue(text, text.contains("\$finish;"))
        assertTrue(text, text.contains("module tb_tbx;"))
    }

    fun `test Verilog module has no logic`() {
        val text = create("Verilog Module", "vm").text
        assertFalse(text, Regex("\\blogic\\b").containsMatchIn(text))
        assertTrue(text, text.contains("wire") && text.contains("reg"))
    }

    fun `test action is in NewGroup before NewFile`() {
        val am = ActionManager.getInstance()
        val group = am.getAction("NewGroup") as DefaultActionGroup
        val ids = group.getChildActionsOrStubs().map { am.getId(it) }
        val mine = ids.indexOf("dev.rtlume.lang.RtlumeCreateHdlFile")
        val newFile = ids.indexOf("NewFile")
        assertTrue("action missing from NewGroup: $ids", mine >= 0)
        assertTrue("NewFile missing: $ids", newFile >= 0)
        assertTrue("must precede NewFile: $ids", mine < newFile)
    }
}
