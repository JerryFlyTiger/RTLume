package dev.rtlume.run.iverilog

import com.intellij.codeInsight.daemon.GutterMark
import com.intellij.execution.lineMarker.RunLineMarkerContributor
import com.intellij.icons.AllIcons
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.lineMarker.LineMarkerActionWrapper
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.CustomizedDataContext
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import dev.rtlume.RtlumePlatformTestCase

/** PLAN.md §4 M13-3 spec 2: the gutter icon is really produced through the platform's RunLineMarkerProvider. */
class RtlumeIverilogRunLineMarkerContributorTest : RtlumePlatformTestCase() {

    private fun runGutters(): List<GutterMark> =
        myFixture.findAllGutters().filter { it.icon == AllIcons.RunConfigurations.TestState.Run }

    fun testGutterAppearsOnceForSv() {
        val file = myFixture.configureByText("top.sv", "module tb;\nendmodule\n")
        var leaf: PsiElement? = PsiTreeUtil.firstChild(file)
        while (leaf != null && leaf.text != "tb") leaf = PsiTreeUtil.nextLeaf(leaf)
        val count = RunLineMarkerContributor.EXTENSION.allForLanguageOrAny(leaf!!.language)
            .count { it is RtlumeIverilogRunLineMarkerContributor }
        assertEquals("plugin.xml 三條註冊依賴 token 語言是 Language.ANY", 1, count)
        val gutter = runGutters().single()
        assertFalse(gutter.tooltipText.isNullOrEmpty())
        assertEquals("Run 'tb'", gutter.tooltipText)
        assertFalse(gutter.tooltipText, gutter.tooltipText!!.contains("top.sv"))
    }

    /** A stale element (module gained ports, daemon not refreshed) gets the generic non-empty "Run", never null or "Run ''". */
    fun testTooltipFallsBackToGenericRunForStaleElement() {
        val portless = myFixture.configureByText("tb.sv", "module tb;\nendmodule\n")
        val provider = RtlumeIverilogRunLineMarkerContributor().getInfo(nameLeaf(portless, "tb"))!!.tooltipProvider!!
        val withPorts = myFixture.addFileToProject("dut.sv", "module dut(input a);\nendmodule\n")
        assertEquals("Run 'tb'", provider.apply(nameLeaf(portless, "tb")))
        assertEquals("Run", provider.apply(nameLeaf(withPorts, "dut")))
    }

    /** Platform path: the gutter's accessible name is @NotNull, so a stale element must not make it throw. */
    fun testAccessibleNameSurvivesStaleElement() {
        myFixture.configureByText("tb.sv", "module tb;\nendmodule\n")
        val gutter = runGutters().single() as com.intellij.openapi.editor.markup.GutterIconRenderer
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
            myFixture.editor.document.insertString(myFixture.editor.document.text.indexOf("tb") + 2, "(input a)")
        }
        com.intellij.psi.PsiDocumentManager.getInstance(project).commitAllDocuments()
        val name = gutter.accessibleName
        assertFalse("accessibleName=$name", name.isNullOrEmpty())
    }

    private fun nameLeaf(file: com.intellij.psi.PsiFile, name: String): PsiElement {
        var leaf: PsiElement? = PsiTreeUtil.firstChild(file)
        while (leaf != null && leaf.text != name) leaf = PsiTreeUtil.nextLeaf(leaf)
        return leaf!!
    }

    fun testGutterAppearsOnceForV() {
        myFixture.configureByText("tb.v", "module tb;\nendmodule\n")
        assertEquals(1, runGutters().size)
    }

    fun testNoGutterForModuleWithPorts() {
        myFixture.configureByText("dut.sv", "module dut(input a);\nendmodule\n")
        assertEquals(0, runGutters().size)
    }

    /** RunnableStatusListener looks contributors up with allForLanguage(file.language), so the file languages must be registered. */
    fun testDoesNotProduceAllPossibleConfigurations() {
        for (name in listOf("tb.sv", "tb.v")) {
            val file = myFixture.configureByText(name, "module tb;\nendmodule\n")
            assertTrue(
                name,
                RunLineMarkerContributor.EXTENSION.allForLanguage(file.language)
                    .any { it is RtlumeIverilogRunLineMarkerContributor && !it.producesAllPossibleConfigurations(file) },
            )
        }
    }

    fun testInfoIsEqualForSameLeaf() {
        val file = myFixture.configureByText("tb.sv", "module tb;\nendmodule\n")
        var leaf: PsiElement? = PsiTreeUtil.firstChild(file)
        while (leaf != null && leaf.text != "tb") leaf = PsiTreeUtil.nextLeaf(leaf)
        val contributor = RtlumeIverilogRunLineMarkerContributor()
        val a = contributor.getInfo(leaf!!)
        assertNotNull(a)
        assertEquals(a, contributor.getInfo(leaf))
    }

    /** The location comes from the platform's LineMarkerActionWrapper, i.e. the real click path. */
    fun testClickPathCreatesModuleConfiguration() {
        myFixture.configureByText("top.sv", "module tb;\nendmodule\n")
        val gutter = runGutters().single() as com.intellij.openapi.editor.markup.GutterIconRenderer
        val group = gutter.popupMenuActions!!
        val wrappers = mutableListOf<LineMarkerActionWrapper>()
        fun collect(a: AnAction) {
            if (a is LineMarkerActionWrapper) wrappers += a
            else if (a is com.intellij.openapi.actionSystem.ActionGroup) a.getChildren(null).forEach { collect(it) }
        }
        collect(group)
        assertTrue("no LineMarkerActionWrapper found", wrappers.isNotEmpty())
        val ctx = CustomizedDataContext.withSnapshot(SimpleDataContext.getProjectContext(project), wrappers.first())
        val configuration = ConfigurationContext.getFromContext(ctx, ActionPlaces.UNKNOWN).configuration!!.configuration
        assertTrue(configuration.javaClass.name, configuration is RtlumeIverilogRunConfiguration)
        assertEquals("tb", (configuration as RtlumeIverilogRunConfiguration).topModule)
        assertEquals("tb", configuration.name)
    }
}
