package dev.rtlume.run.verilator

import com.intellij.codeInsight.daemon.impl.GutterIntentionMenuContributor
import com.intellij.codeInsight.daemon.impl.ShowIntentionsPass
import com.intellij.codeInsight.intention.impl.CachedIntentions
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.impl.RunManagerImpl
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.CustomizedDataContext
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DataSnapshotProvider
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.run.iverilog.RtlumeIverilogRunConfigurationProducer
import dev.rtlume.run.yosys.RtlumeYosysRunConfigurationProducer

/**
 * PLAN.md M16-C2 (F1), M20: with the iverilog, Verilator and Yosys producers registered, the gutter's Run stays
 * the one-click `Run 'tb'` (iverilog) unless a Verilator or Yosys configuration for the context is already saved
 * (then it reuses that one, still one click), while the editor right-click Run offers all three when nothing is saved. Presentation is read the way the
 * platform shows it: `isPerformGroup` false turns the click into a submenu.
 */
class RtlumeRunMenuPresentationTest : RtlumePlatformTestCase() {

    private class Shown(val text: String?, val performGroup: Boolean, val children: List<String?>)

    private val saved = mutableListOf<RunnerAndConfigurationSettings>()

    override fun tearDown() {
        try {
            val rm = RunManager.getInstance(project)
            saved.forEach { rm.removeConfiguration(it) }
            saved.clear()
        } finally {
            super.tearDown()
        }
    }

    private fun nameLeaf(file: PsiFile, name: String): PsiElement {
        var leaf: PsiElement? = PsiTreeUtil.firstChild(file)
        while (leaf != null && leaf.text != name) leaf = PsiTreeUtil.nextLeaf(leaf)
        return leaf ?: error("no leaf '$name' in ${file.text}")
    }

    /** Saves a temporary configuration for module [module] of [file], like a past Run would. */
    private fun save(
        file: PsiFile,
        verilator: Boolean,
        module: String = "tb",
        yosys: Boolean = false,
    ): RunnerAndConfigurationSettings {
        require(!(verilator && yosys)) { "pick one producer per save()" }
        val context = ConfigurationContext(nameLeaf(file, module))
        val producer = when {
            yosys -> RtlumeYosysRunConfigurationProducer()
            verilator -> RtlumeVerilatorRunConfigurationProducer()
            else -> RtlumeIverilogRunConfigurationProducer()
        }
        val settings = producer.createConfigurationFromContext(context)!!.configurationSettings
        (RunManager.getInstance(project) as RunManagerImpl).setTemporaryConfiguration(settings)
        saved += settings
        return settings
    }

    private fun open(): PsiFile {
        val file = myFixture.configureByText("top.sv", "module tb;\nendmodule\n")
        myFixture.editor.caretModel.moveToOffset(file.text.indexOf("tb"))
        return file
    }

    private fun gutterShown(): List<Shown> =
        gutterShown(myFixture.findAllGutters().single { it.icon == AllIcons.RunConfigurations.TestState.Run } as GutterIconRenderer)

    /** One entry per Run gutter icon in the file, in editor order. */
    private fun allGutterShown(): List<List<Shown>> =
        myFixture.findAllGutters().filter { it.icon == AllIcons.RunConfigurations.TestState.Run }
            .map { gutterShown(it as GutterIconRenderer) }

    private fun gutterShown(gutter: GutterIconRenderer): List<Shown> {
        val wrappers = (gutter.popupMenuActions as ActionGroup).getChildren(null)
        return wrappers.filter { it is DataSnapshotProvider }.map {
            val ctx = CustomizedDataContext.withSnapshot(SimpleDataContext.getProjectContext(project), it as DataSnapshotProvider)
            show(it, ctx, ActionPlaces.EDITOR_GUTTER_POPUP)
        }
    }

    /** The plain `Run 'x'` item (not "with Coverage"); lists every item's text when it is not exactly one. */
    private fun List<Shown>.runItem(): Shown {
        val matches = filter { it.text?.startsWith("Run '") == true && !it.text.endsWith("with Coverage") }
        if (matches.size != 1) fail("expected exactly one plain Run item, got ${map { "'${it.text}'" }}")
        return matches.single()
    }

    private fun rightClickRun(file: PsiFile): Shown {
        val ctx = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(CommonDataKeys.EDITOR, myFixture.editor)
            .add(CommonDataKeys.VIRTUAL_FILE, file.virtualFile)
            .build()
        return show(ActionManager.getInstance().getAction("RunClass"), ctx, ActionPlaces.EDITOR_POPUP)
    }

    private fun show(action: AnAction, ctx: DataContext, place: String): Shown {
        val e = AnActionEvent.createEvent(ctx, action.templatePresentation.clone(), place, ActionUiKind.POPUP, null)
        ActionUtil.performDumbAwareUpdate(action, e, false)
        val kids = if (action is ActionGroup) action.getChildren(e).map { it.templatePresentation.text } else emptyList()
        return Shown(e.presentation.text, e.presentation.isPerformGroup, kids)
    }

    /**
     * Texts of the gutter items in the Alt+Enter menu, built the way the platform does
     * (`CachedIntentions.wrapAndUpdateGutters`, place `INTENTION_MENU`). Internal API: a platform upgrade
     * may need this lookup changed.
     */
    private fun altEnterGutterTexts(file: PsiFile): List<String?> {
        myFixture.findAllGutters() // runs highlighting so the line markers exist
        val info = ShowIntentionsPass.IntentionsInfo()
        GutterIntentionMenuContributor().collectActions(myFixture.editor, file, info, -1, myFixture.editor.caretModel.offset)
        val cached = CachedIntentions.create(project, file, myFixture.editor, info)
        cached.wrapAndUpdateGutters()
        return cached.gutters.map { it.text }
    }

    fun testAltEnterGutterRunIsOneClickIverilogOnly() {
        val file = open()
        val texts = altEnterGutterTexts(file)
        assertTrue("expected plain Run 'tb' in $texts", "Run 'tb'" in texts)
        assertTrue(texts.none { it?.contains("Verilator") == true })
        assertTrue(texts.none { it?.contains("Yosys") == true })
    }

    fun testAltEnterGutterRunReusesSavedYosysConfiguration() {
        val file = open()
        save(file, verilator = false, yosys = true)
        val texts = altEnterGutterTexts(file)
        assertTrue("expected Run 'tb (Yosys)' in $texts", "Run 'tb (Yosys)'" in texts)
        assertFalse("Run 'tb'" in texts)
    }

    fun testAltEnterGutterRunReusesSavedVerilatorConfiguration() {
        val file = open()
        save(file, verilator = true)
        val texts = altEnterGutterTexts(file)
        assertTrue("expected Run 'tb (Verilator)' in $texts", "Run 'tb (Verilator)'" in texts)
        assertFalse("Run 'tb'" in texts)
    }

    fun testGutterIgnoresSavedVerilatorOfAnotherFile() {
        val other = myFixture.addFileToProject("other.sv", "module tb;\nendmodule\n")
        save(other, verilator = true)
        open()
        val run = gutterShown().runItem()
        assertEquals("Run 'tb'", run.text)
        assertTrue(run.performGroup)
        assertTrue(run.children.isEmpty())
    }

    fun testGutterIgnoresSavedVerilatorOfAnotherModule() {
        val file = myFixture.configureByText("top.sv", "module tb_a;\nendmodule\nmodule tb_b;\nendmodule\n")
        save(file, verilator = true, module = "tb_a")
        val runs = allGutterShown().map { it.runItem() }
        assertEquals(listOf<String?>("Run 'tb_a (Verilator)'", "Run 'tb_b'"), runs.map { it.text })
        assertTrue(runs.all { it.performGroup && it.children.isEmpty() })
    }

    fun testGutterRunIsOneClickIverilogOnly() {
        open()
        val shown = gutterShown()
        val run = shown.runItem()
        assertEquals("Run 'tb'", run.text)
        assertTrue(run.performGroup)
        assertTrue(run.children.isEmpty())
        assertTrue(shown.none { it.text?.contains("Verilator") == true })
        assertTrue(shown.none { it.text?.contains("Yosys") == true })
    }

    fun testGutterRunReusesSavedYosysConfiguration() {
        val file = open()
        val settings = save(file, verilator = false, yosys = true)
        val run = gutterShown().runItem()
        assertEquals("Run 'tb (Yosys)'", run.text)
        assertSame(settings, existingOf("Run 'tb (Yosys)'"))
        assertTrue(run.performGroup)
        assertTrue(run.children.isEmpty())
    }

    fun testGutterIgnoresSavedYosysOfAnotherFile() {
        val other = myFixture.addFileToProject("other.sv", "module tb;\nendmodule\n")
        save(other, verilator = false, yosys = true)
        open()
        val run = gutterShown().runItem()
        assertEquals("Run 'tb'", run.text)
        assertTrue(run.performGroup)
        assertTrue(run.children.isEmpty())
    }

    fun testGutterRunWithOnlyIverilogSavedStaysIverilog() {
        val file = open()
        save(file, verilator = false)
        val run = gutterShown().runItem()
        assertEquals("Run 'tb'", run.text)
        assertTrue(run.performGroup)
        assertTrue(run.children.isEmpty())
    }

    fun testGutterRunReusesSavedVerilatorConfiguration() {
        val file = open()
        val settings = save(file, verilator = true)
        val shown = gutterShown()
        val run = shown.runItem()
        assertEquals("Run 'tb (Verilator)'", run.text)
        val gutter = myFixture.findAllGutters().single { it.icon == AllIcons.RunConfigurations.TestState.Run } as GutterIconRenderer
        val wrapper = (gutter.popupMenuActions as ActionGroup).getChildren(null).filterIsInstance<DataSnapshotProvider>().first { w ->
            val c = CustomizedDataContext.withSnapshot(SimpleDataContext.getProjectContext(project), w)
            show(w as AnAction, c, ActionPlaces.EDITOR_GUTTER_POPUP).text == "Run 'tb (Verilator)'"
        }
        val dataContext = CustomizedDataContext.withSnapshot(SimpleDataContext.getProjectContext(project), wrapper)
        assertSame(settings, ConfigurationContext.getFromContext(dataContext, ActionPlaces.EDITOR_GUTTER_POPUP).findExisting())
        assertTrue(run.performGroup)
        assertTrue(run.children.isEmpty())
    }

    /** The configuration the gutter item with [text] would run (platform `findExisting`). */
    private fun existingOf(text: String): RunnerAndConfigurationSettings? {
        val gutter = myFixture.findAllGutters().single { it.icon == AllIcons.RunConfigurations.TestState.Run } as GutterIconRenderer
        val wrapper = (gutter.popupMenuActions as ActionGroup).getChildren(null).filterIsInstance<DataSnapshotProvider>().first { w ->
            val c = CustomizedDataContext.withSnapshot(SimpleDataContext.getProjectContext(project), w)
            show(w as AnAction, c, ActionPlaces.EDITOR_GUTTER_POPUP).text == text
        }
        val dataContext = CustomizedDataContext.withSnapshot(SimpleDataContext.getProjectContext(project), wrapper)
        return ConfigurationContext.getFromContext(dataContext, ActionPlaces.EDITOR_GUTTER_POPUP).findExisting()
    }

    fun testGutterRunWithVerilatorAndYosysSavedIsOneClickVerilator() {
        val file = open()
        save(file, verilator = true)
        save(file, verilator = false, yosys = true)
        assertEquals(2, saved.map { it.type.id }.toSet().size)
        val run = gutterShown().runItem()
        assertEquals("Run 'tb (Verilator)'", run.text)
        assertTrue(run.performGroup)
        assertTrue(run.children.isEmpty())
    }

    fun testGutterRunWithBothSavedIsOneClickIverilog() {
        val file = open()
        save(file, verilator = false)
        save(file, verilator = true)
        val run = gutterShown().runItem()
        assertEquals("Run 'tb'", run.text)
        assertTrue(run.performGroup)
        assertTrue(run.children.isEmpty())
    }

    fun testEditorPopupRunOffersAllThreeIverilogVerilatorYosysInOrder() {
        val file = open()
        val run = rightClickRun(file)
        assertEquals("Run", run.text)
        assertFalse(run.performGroup)
        assertEquals(listOf<String?>("tb", "tb (Verilator)", "tb (Yosys)"), run.children)
    }

    fun testEditorPopupRunWithOnlyYosysSavedIsOneClickYosys() {
        val file = open()
        save(file, verilator = false, yosys = true)
        val run = rightClickRun(file)
        assertEquals("Run 'tb (Yosys)'", run.text)
        assertTrue(run.performGroup)
        assertTrue(run.children.isEmpty())
    }

    fun testEditorPopupRunWithVerilatorAndYosysSavedIsOneClickVerilator() {
        val file = open()
        save(file, verilator = true)
        save(file, verilator = false, yosys = true)
        assertEquals(2, saved.map { it.type.id }.toSet().size)
        val run = rightClickRun(file)
        assertEquals("Run 'tb (Verilator)'", run.text)
        assertTrue(run.performGroup)
        assertTrue(run.children.isEmpty())
    }

    fun testEditorPopupRunWithBothSavedIsOneClickIverilog() {
        val file = open()
        save(file, verilator = false)
        save(file, verilator = true)
        val run = rightClickRun(file)
        assertEquals("Run 'tb'", run.text)
        assertTrue(run.performGroup)
        assertTrue(run.children.isEmpty())
    }

    fun testEditorPopupRunWithAllThreeSavedIsOneClickIverilog() {
        val file = open()
        save(file, verilator = false)
        save(file, verilator = true)
        save(file, verilator = false, yosys = true)
        val run = rightClickRun(file)
        assertEquals("Run 'tb'", run.text)
        assertTrue(run.performGroup)
        assertTrue(run.children.isEmpty())
    }
}
