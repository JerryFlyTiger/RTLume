package dev.rtlume.run.iverilog

import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import dev.rtlume.RtlumePlatformTestCase

/** PLAN.md §4 M13-3 spec 4: detection and gutter contributor. */
class RtlumePortlessModuleTest : RtlumePlatformTestCase() {

    private var counter = 0

    private fun leaves(text: String): List<PsiElement> {
        val file = myFixture.addFileToProject("a${counter++}.sv", text)
        val result = mutableListOf<PsiElement>()
        var leaf: PsiElement? = PsiTreeUtil.firstChild(file)
        while (leaf != null) {
            result += leaf
            leaf = PsiTreeUtil.nextLeaf(leaf)
        }
        return result
    }

    private fun detected(text: String): List<String> = leaves(text).mapNotNull { RtlumePortlessModule.nameOf(it) }

    fun testMarked() {
        assertEquals(listOf("tb"), detected("module tb;\nendmodule\n"))
        assertEquals(listOf("tb"), detected("module tb();\nendmodule\n"))
        assertEquals(listOf("tb"), detected("module tb ( ) ;\nendmodule\n"))
        assertEquals(listOf("tb"), detected("module tb #(parameter N=1) ();\nendmodule\n"))
        assertEquals(listOf("tb"), detected("module tb #(.N(1)) ;\nendmodule\n"))
        assertEquals(listOf("tb"), detected("module tb #(parameter M=(1+(2))) ;\nendmodule\n"))
        assertEquals(listOf("tb"), detected("module tb /* c */ ; endmodule\n"))
        assertEquals(listOf("tb"), detected("module tb // c\n;\nendmodule\n"))
        assertEquals(listOf("tb"), detected("module tb ( /* none */ ) ;\nendmodule\n"))
        assertEquals(listOf("tb"), detected("module /* c */ tb;\nendmodule\n"))
        assertEquals(listOf("tb"), detected("macromodule tb;\nendmodule\n"))
        assertEquals(listOf("tb"), detected("module automatic tb;\nendmodule\n"))
        assertEquals(listOf("tb"), detected("module static tb;\nendmodule\n"))
    }

    fun testCastApostropheInParameterListIsMarked() {
        assertEquals(listOf("tb"), detected("module tb #(parameter int W = int'(8)) ;\nendmodule\n"))
        assertEquals(listOf("tb"), detected("module tb #(parameter int W = int'(8)) ();\nendmodule\n"))
    }

    fun testDefineBodiesAreNotMarked() {
        assertEquals(emptyList<String>(), detected("`define MK module tb;\n"))
        assertEquals(emptyList<String>(), detected("`define DECL(n) module n;\n"))
        assertEquals(emptyList<String>(), detected("`define X \\\nmodule tb;\n"))
        assertEquals(emptyList<String>(), detected("`define X a \\\n b \\\n module tb;\n"))
        assertEquals(listOf("tb"), detected("`define X 1\nmodule tb;\nendmodule\n"))
        assertEquals(listOf("tb"), detected("`define X \\\n 1\nmodule tb;\nendmodule\n"))
    }

    fun testDefineThenBlankLineOrIndentedModuleIsMarked() {
        assertEquals(listOf("tb"), detected("`define X 1\n\nmodule tb;\nendmodule\n"))
        assertEquals(listOf("tb"), detected("`define X 1\n    module tb;\nendmodule\n"))
    }

    fun testNonDefineDirectiveOnSameLineIsMarked() {
        assertEquals(listOf("tb"), detected("`ifdef X module tb;\nendmodule\n`endif\n"))
    }

    fun testNotMarked() {
        assertEquals(emptyList<String>(), detected("module dut(input a);\nendmodule\n"))
        assertEquals(emptyList<String>(), detected("module dut (a, b);\nendmodule\n"))
        assertEquals(emptyList<String>(), detected("module dut #(parameter N=1) (input a);\nendmodule\n"))
        assertEquals(emptyList<String>(), detected("module dut #(parameter N=1) (a);\nendmodule\n"))
        assertEquals(emptyList<String>(), detected("extern module tb;\n"))
        assertEquals(emptyList<String>(), detected("extern module tb ();\n"))
        assertEquals(emptyList<String>(), detected("module \\tb ;\nendmodule\n"))
        assertEquals(emptyList<String>(), detected("// module tb;\n"))
        assertEquals(emptyList<String>(), detected("/* module tb; */\n"))
        assertEquals(emptyList<String>(), detected("\$display(\"module tb;\");\n"))
        assertEquals(emptyList<String>(), detected("module tb #(parameter N=1\n"))
        assertEquals(emptyList<String>(), detected("module tb\n"))
        assertEquals(emptyList<String>(), detected("module tb import p::*; ;\nendmodule\n"))
    }

    fun testUnbalancedParameterListIsNotMarked() {
        // `#( ... ( ) ;` never closes the `#(` - only a balanced match may reach `;`.
        assertEquals(emptyList<String>(), detected("module tb #(parameter N=(1) ;\nendmodule\n"))
    }

    fun testTwoModulesBothMarked() {
        assertEquals(listOf("tb1", "tb2"), detected("module tb1;\nendmodule\nmodule tb2();\nendmodule\n"))
    }

    fun testContributorMarksOnlyNameToken() {
        val contributor = RtlumeIverilogRunLineMarkerContributor()
        val all = leaves("module tb;\nendmodule\n")
        val withInfo = all.filter { contributor.getInfo(it) != null }
        assertEquals(1, withInfo.size)
        assertEquals("tb", withInfo.single().text)
        assertNull(contributor.getInfo(all.first { it.text == "module" }))
        assertNull(contributor.getInfo(all.first { it.text == ";" }))
        assertNull(contributor.getInfo(all.first().containingFile))
    }
}
