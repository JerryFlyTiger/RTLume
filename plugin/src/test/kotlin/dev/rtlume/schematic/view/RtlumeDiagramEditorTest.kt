package dev.rtlume.schematic.view

import com.github.weisj.jsvg.parser.LoaderContext
import com.github.weisj.jsvg.parser.SVGLoader
import com.github.weisj.jsvg.view.ViewBox
import com.intellij.ide.ui.LafManager
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.ex.FileEditorProviderManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.JBColor
import com.intellij.util.IncorrectOperationException
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.schematic.DotPalette
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import javax.swing.JLabel

/**
 * `TestEditorManagerImpl` (what `BasePlatformTestCase` uses) does not consult the
 * `fileEditorProvider` EP; it only honours `FileEditorProvider.KEY` user data on the file.
 * [testOpenFileWithProviderKeyUsesOurEditor] therefore selects our provider through that KEY,
 * which is only the test environment's way of choosing. That the real EP selection picks
 * our provider is covered by [testProviderListIsExactlyOurs] and the runIde smoke test (M23 F).
 */
class RtlumeDiagramEditorTest : RtlumePlatformTestCase() {

    private val created = mutableListOf<RtlumeDiagramEditor>()

    override fun tearDown() {
        try {
            val editors = created.toList()
            created.clear()
            for (e in editors) Disposer.dispose(e)
        } finally {
            super.tearDown()
        }
    }

    /** Default palette is the opposite of the current theme, so a Laf event is a real change. */
    private fun diagram(
        title: String = "Schematic: top",
        notes: List<String> = listOf("note one"),
        palette: DotPalette = dotPaletteFor(!JBColor.isBright()),
    ) = RtlumeDiagram(title, "<svg/>", DotLayout(emptyList(), 10.0, 10.0), emptyMap(), notes, Path.of("."), palette)

    private fun publishLaf() {
        ApplicationManager.getApplication().messageBus.syncPublisher(LafManagerListener.TOPIC)
            .lookAndFeelChanged(LafManager.getInstance())
    }

    private fun open(file: RtlumeDiagramFile): RtlumeDiagramEditor {
        val e = RtlumeDiagramEditorProvider().createEditor(project, file) as RtlumeDiagramEditor
        created.add(e)
        return e
    }

    private fun texts(c: Component): List<String> {
        val out = mutableListOf<String>()
        if (c is JLabel) out.add(c.text)
        if (c is Container) for (ch in c.components) out.addAll(texts(ch))
        return out
    }

    fun testAcceptOnlyDiagramFile() {
        val p = RtlumeDiagramEditorProvider()
        assertTrue(p.accept(project, RtlumeDiagramFile(diagram())))
        assertFalse(p.accept(project, LightVirtualFile("x.txt", "hi")))
        assertFalse(p.acceptRequiresReadAction())
    }

    fun testPolicyAndTypeId() {
        val p = RtlumeDiagramEditorProvider()
        assertEquals(FileEditorPolicy.HIDE_DEFAULT_EDITOR, p.policy)
        assertEquals("rtlume-diagram", p.editorTypeId)
    }

    fun testProviderListIsExactlyOurs() {
        val list = FileEditorProviderManager.getInstance().getProviderList(project, RtlumeDiagramFile(diagram()))
        assertEquals(1, list.size)
        assertTrue(list[0] is RtlumeDiagramEditorProvider)
    }

    fun testFileIsNamedAndReadOnly() {
        val f = RtlumeDiagramFile(diagram("Title A"))
        assertEquals("Title A", f.name)
        assertFalse(f.isWritable)
    }

    fun testOpenFileWithProviderKeyUsesOurEditor() {
        val f = RtlumeDiagramFile(diagram())
        f.putUserData(FileEditorProvider.KEY, RtlumeDiagramEditorProvider())
        var calls = 0
        f.onThemeChanged = { calls++ }
        val manager = FileEditorManager.getInstance(project)
        val opened = manager.openFile(f, true)
        try {
            assertEquals(1, opened.size)
            val e = opened[0] as RtlumeDiagramEditor
            assertSame(f, e.file)
            val got = manager.getEditors(f)
            assertEquals(1, got.size)
            assertTrue(got[0] is RtlumeDiagramEditor)
        } finally {
            manager.closeFile(f)
        }
        // The file's palette is the opposite of the theme: a lingering subscription would call back.
        publishLaf()
        assertEquals(0, calls)
    }

    fun testCreatedEditorBasics() {
        val f = RtlumeDiagramFile(diagram())
        val e = open(f)
        assertSame(f, e.file)
        assertEquals("Diagram", e.name)
        assertFalse(e.isModified)
        assertTrue(e.isValid)
    }

    fun testComponentShowsHintAndNotes() {
        val e = open(RtlumeDiagramFile(diagram(notes = listOf("alpha note", "beta note"))))
        val all = texts(e.component)
        assertEquals(all.toString(), DIAGRAM_SCOPE_NOTE, all.first())
        assertTrue(all.toString(), all.any { it.contains("default parameters") && it.contains("interface") })
        assertTrue(all.contains("alpha note"))
        assertTrue(all.contains("beta note"))
        assertTrue(all.contains("Schematic: top"))
    }

    fun testThemeChangeInvokesCallbackOncePerPaletteChange() {
        val f = RtlumeDiagramFile(diagram())
        var calls = 0
        var arg: RtlumeDiagramFile? = null
        f.onThemeChanged = {
            calls++
            arg = it
        }
        open(f)
        publishLaf()
        assertEquals(1, calls)
        assertSame(f, arg)
        publishLaf()
        assertEquals(1, calls)
    }

    fun testTwoEditorsOfOneFileCallBackOnce() {
        val f = RtlumeDiagramFile(diagram())
        var calls = 0
        f.onThemeChanged = { calls++ }
        open(f)
        open(f)
        publishLaf()
        assertEquals(1, calls)
    }

    fun testSamePaletteAsThemeDoesNotCallBack() {
        val f = RtlumeDiagramFile(diagram(palette = currentDotPalette()))
        var calls = 0
        f.onThemeChanged = { calls++ }
        open(f)
        publishLaf()
        assertEquals(0, calls)
    }

    fun testNoCallbackAfterEditorDispose() {
        val f = RtlumeDiagramFile(diagram())
        var calls = 0
        f.onThemeChanged = { calls++ }
        val e = open(f)
        created.remove(e)
        Disposer.dispose(e)
        publishLaf()
        assertEquals(0, calls)
    }

    fun testNullThemeCallbackDoesNotThrow() {
        val f = RtlumeDiagramFile(diagram())
        assertNull(f.onThemeChanged)
        open(f)
        publishLaf()
    }

    fun testUpdateRecordsNewPalette() {
        val f = RtlumeDiagramFile(diagram())
        var calls = 0
        f.onThemeChanged = { calls++ }
        open(f)
        f.update(diagram(palette = currentDotPalette()))
        publishLaf()
        assertEquals(0, calls)
    }

    fun testDotPaletteFor() {
        assertEquals(DotPalette.LIGHT, dotPaletteFor(true))
        assertEquals(DotPalette.DARK, dotPaletteFor(false))
    }

    fun testSplitEditorsFollowUpdatesAndListenerIsRemoved() {
        val f = RtlumeDiagramFile(diagram(notes = listOf("old note")))
        val e1 = open(f)
        val e2 = open(f)
        e1.setDiagram(diagram("Second", listOf("new note")))
        for (e in listOf(e1, e2)) {
            val all = texts(e.component)
            assertTrue(all.toString(), all.contains("new note"))
            assertFalse(all.contains("old note"))
        }
        created.remove(e2)
        Disposer.dispose(e2)
        e1.setDiagram(diagram("Third", listOf("third note")))
        assertTrue(texts(e1.component).contains("third note"))
        val stale = texts(e2.component)
        assertTrue(stale.toString(), stale.contains("new note"))
        assertFalse(stale.contains("third note"))
    }

    fun testUpdateRecordsPaletteOfTheDiagramNotOfTheTheme() {
        val f = RtlumeDiagramFile(diagram(palette = currentDotPalette()))
        var calls = 0
        f.onThemeChanged = { calls++ }
        open(f)
        val other = if (currentDotPalette() == DotPalette.LIGHT) DotPalette.DARK else DotPalette.LIGHT
        f.update(diagram(palette = other))
        publishLaf()
        assertEquals(1, calls)
    }

    fun testListenerUnderDisposedParentIsNotKept() {
        val f = RtlumeDiagramFile(diagram())
        val parent = Disposer.newDisposable()
        Disposer.dispose(parent)
        var calls = 0
        try {
            f.addDiagramListener(parent) { calls++ }
            fail("registering under a disposed parent should throw")
        } catch (expected: IncorrectOperationException) {
            // Disposer rejected the parent
        }
        f.update(diagram("Other"))
        assertEquals(0, calls)
    }

    fun testUpdateOffEdtFails() {
        val f = RtlumeDiagramFile(diagram())
        val future = ApplicationManager.getApplication().executeOnPooledThread {
            f.update(diagram("Other"))
        }
        try {
            future.get(10, TimeUnit.SECONDS)
            fail("update off the EDT should throw")
        } catch (expected: ExecutionException) {
            // assertIsDispatchThread rejected the call
        }
        assertEquals("Schematic: top", f.diagram.title)
    }

    fun testSetDiagramReplacesFileAndNotes() {
        val f = RtlumeDiagramFile(diagram(notes = listOf("old note")))
        val e = open(f)
        val d2 = diagram("Second", listOf("new note"))
        e.setDiagram(d2)
        assertSame(d2, f.diagram)
        val all = texts(e.component)
        assertTrue(all.contains("new note"))
        assertFalse(all.contains("old note"))
        assertTrue(all.contains("Second"))
    }

    fun testJsvgRendersFixtures() {
        for (name in listOf("schem.svg", "fsm.svg")) {
            val bytes = javaClass.getResourceAsStream("/schematic/view/$name")!!.use { it.readBytes() }
            val doc = SVGLoader().load(bytes.inputStream(), null, LoaderContext.createDefault())
            assertNotNull(name, doc)
            val w = 600
            val h = 400
            val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
            val g = img.createGraphics()
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = Color.WHITE
            g.fillRect(0, 0, w, h)
            doc!!.render(null, g, ViewBox(0f, 0f, w.toFloat(), h.toFloat()))
            g.dispose()
            var nonBg = 0
            for (y in 0 until h) for (x in 0 until w) if ((img.getRGB(x, y) and 0xffffff) != 0xffffff) nonBg++
            assertTrue("$name nonBg=$nonBg", nonBg > 0)
        }
    }
}
