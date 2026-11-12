package dev.rtlume.schematic.view

import com.github.weisj.jsvg.parser.LoaderContext
import com.github.weisj.jsvg.parser.SVGLoader
import com.github.weisj.jsvg.view.ViewBox
import com.intellij.ide.ui.LafManager
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.components.JBScrollPane
import dev.rtlume.lsp.RtlumeLspNotifications
import dev.rtlume.schematic.DotNodeInfo
import dev.rtlume.schematic.DotNodeKind
import java.awt.Point
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.JButton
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

    private fun canvasOf(c: Component): RtlumeDiagramCanvas? {
        if (c is RtlumeDiagramCanvas) return c
        if (c is Container) for (ch in c.components) canvasOf(ch)?.let { return it }
        return null
    }

    fun testSetDiagramKeepsCanvasAndUserZoom() {
        val e = open(RtlumeDiagramFile(diagram()))
        val canvas = canvasOf(e.component)!!
        assertSame(canvas, e.preferredFocusedComponent)
        canvas.setZoom(2.5)
        e.setDiagram(diagram("Second", listOf("new note")))
        assertSame(canvas, canvasOf(e.component))
        assertEquals(2.5, canvas.zoom, 0.0)
    }

    fun testDiagramReachesTheCanvas() {
        val e = open(RtlumeDiagramFile(diagram()))
        val canvas = canvasOf(e.component)!!
        assertEquals(java.awt.Dimension(10, 10), canvas.preferredSize)
        canvas.setZoom(2.5)
        e.setDiagram(
            RtlumeDiagram(
                "Second", "<svg/>", DotLayout(emptyList(), 20.0, 30.0), emptyMap(), emptyList(), Path.of("."),
                dotPaletteFor(!JBColor.isBright()),
            ),
        )
        assertEquals(java.awt.Dimension(50, 75), canvas.preferredSize)
    }

    // ---- D2b2: product navigation, toolbar ----

    private fun oneBoxDiagram(dir: Path, src: String?) = RtlumeDiagram(
        "T", "<svg/>", DotLayout(listOf(DotNodeBox("n1", 0.0, 0.0, 100.0, 100.0)), 100.0, 100.0),
        mapOf("n1" to DotNodeInfo("n1", "u1", src, DotNodeKind.CELL, "leaf")),
        emptyList(), dir, dotPaletteFor(!JBColor.isBright()),
    )

    private fun clickCentre(c: RtlumeDiagramCanvas) {
        for (id in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED)) {
            val down = if (id == MouseEvent.MOUSE_RELEASED) 0 else InputEvent.BUTTON1_DOWN_MASK
            c.dispatchEvent(MouseEvent(c, id, System.currentTimeMillis(), down, 50, 50, 1, false, MouseEvent.BUTTON1))
        }
    }

    /** Clicks the node of a diagram whose src is [src] in a real file with [content]; returns the caret offset. */
    private fun caretAfterClick(content: String, charset: Charset = Charsets.UTF_8, src: (String) -> String): Int {
        var dir: Path? = null
        try {
            dir = Files.createTempDirectory("rtlume-nav").toRealPath()
            VfsRootAccess.allowRootAccess(testRootDisposable, dir.toString())
            val file = dir.resolve("a.sv")
            Files.write(file, content.toByteArray(charset))
            if (charset != Charsets.UTF_8) {
                val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)!!
                ApplicationManager.getApplication().runWriteAction { vf.charset = charset }
                assertEquals(charset, vf.charset)
            }
            val e = open(RtlumeDiagramFile(oneBoxDiagram(dir, src("a.sv"))))
            clickCentre(canvasOf(e.component)!!)
            var offset = -1
            PlatformTestUtil.waitWithEventsDispatching("editor did not open", {
                val ed = FileEditorManager.getInstance(project).selectedTextEditor
                if (ed != null && ed.virtualFile?.name == "a.sv") offset = ed.caretModel.offset
                offset >= 0
            }, 20)
            return offset
        } finally {
            val manager = FileEditorManager.getInstance(project)
            manager.openFiles.firstOrNull { it.name == "a.sv" }?.let { manager.closeFile(it) }
            deleteTempDir(dir)
        }
    }

    private fun deleteTempDir(dir: Path?) {
        if (dir == null) return
        assertTrue("temp dir was not deleted: $dir", dir.toFile().deleteRecursively())
        assertFalse(Files.exists(dir))
    }

    /**
     * Clicks the node of a diagram whose src is [src] after [setup] prepared the temp directory, and returns the
     * "Source file not found" notifications of our group (other notifications on the bus are ignored).
     */
    private fun notFoundNotificationsAfterClick(src: String, setup: (Path) -> Unit = {}): List<Notification> {
        var dir: Path? = null
        val notifications = CopyOnWriteArrayList<Notification>()
        val disposable = Disposer.newDisposable()
        try {
            dir = Files.createTempDirectory("rtlume-nav").toRealPath()
            VfsRootAccess.allowRootAccess(testRootDisposable, dir.toString())
            setup(dir)
            project.messageBus.connect(disposable).subscribe(
                Notifications.TOPIC,
                object : Notifications {
                    override fun notify(notification: Notification) {
                        if (notification.groupId == RtlumeLspNotifications.GROUP_ID &&
                            notification.content.startsWith("Source file not found")
                        ) {
                            notifications.add(notification)
                        }
                    }
                },
            )
            val e = open(RtlumeDiagramFile(oneBoxDiagram(dir, src)))
            clickCentre(canvasOf(e.component)!!)
            PlatformTestUtil.waitWithEventsDispatching("no notification", { notifications.isNotEmpty() }, 20)
            assertNull(FileEditorManager.getInstance(project).selectedTextEditor)
            return notifications.toList()
        } finally {
            Disposer.dispose(disposable)
            deleteTempDir(dir)
        }
    }

    fun testProductNavigateLandsOnLineAndColumn() {
        val text = "module m;\n  wire foo;\nendmodule\n"
        assertEquals(text.indexOf("foo"), caretAfterClick(text) { "$it:2.8-2.11" })
    }

    fun testProductNavigateConvertsBytesToCharsAfterChinese() {
        val text = "// x\nwire 中文 = foo;\n"
        // bytes before foo on line 2: "wire " 5 + 6 for 中文 + " = " 3 = 14 -> 1-based column 15
        assertEquals(text.indexOf("foo"), caretAfterClick(text) { "$it:2.15-2.18" })
    }

    fun testProductNavigateTabIsOneColumn() {
        val text = "a\n\t\twire foo;\n"
        // two tabs = two bytes; foo starts after "wire " -> byte 7 -> 1-based column 8
        assertEquals(text.indexOf("foo"), caretAfterClick(text) { "$it:2.8-2.11" })
    }

    fun testProductNavigateLinePastEndOfFileLandsAtTheEnd() {
        val text = "ab\ncd\n"
        assertEquals(text.length, caretAfterClick(text) { "$it:99.1-99.2" })
    }

    fun testProductNavigateColumnPastEndOfLineLandsAtTheLineEnd() {
        val text = "ab\ncd\n"
        assertEquals(text.indexOf("cd") + 2, caretAfterClick(text) { "$it:2.50-2.51" })
    }

    fun testProductNavigateMissingFileNotifies() {
        val found = notFoundNotificationsAfterClick("nope.sv:1.1-1.2")
        assertTrue(found.toString(), found.any { it.content.contains("nope.sv") })
    }

    fun testProductNavigateDirectoryNotifies() {
        val found = notFoundNotificationsAfterClick("a.sv:1.1-1.2") { Files.createDirectory(it.resolve("a.sv")) }
        assertTrue(found.toString(), found.any { it.content.contains("a.sv") })
    }

    fun testProductNavigateNotificationEscapesXmlInThePath() {
        val found = notFoundNotificationsAfterClick("a&b.sv:1.1-1.2")
        assertTrue(found.toString(), found.any { it.content.contains("a&amp;b.sv") })
        assertTrue(found.toString(), found.none { it.content.contains("a&b.sv") })
    }

    fun testProductNavigateUsesTheCharsetOfTheFile() {
        // ISO-8859-1: 'é' is one byte, so foo starts at byte 7 (1-based column 8); read as UTF-8 it would land one early
        val text = "é wire foo;\n"
        assertEquals(text.indexOf("foo"), caretAfterClick(text, Charsets.ISO_8859_1) { "$it:1.8-1.11" })
    }

    private fun button(c: Component, text: String): JButton? {
        if (c is JButton && c.text == text) return c
        if (c is Container) for (ch in c.components) button(ch, text)?.let { return it }
        return null
    }

    fun testToolbarFitResetsScrollEvenWhenZoomIsUnchanged() {
        val e = open(RtlumeDiagramFile(oneBoxDiagram(Path.of("."), null)))
        val canvas = canvasOf(e.component)!!
        // 5000 x 5000 does not fit 50 x 50 even at MIN zoom, so Fit leaves the zoom at MIN and the view scrollable
        e.setDiagram(
            RtlumeDiagram(
                "Big", "<svg/>", DotLayout(emptyList(), 5000.0, 5000.0), emptyMap(), emptyList(), Path.of("."),
                dotPaletteFor(!JBColor.isBright()),
            ),
        )
        val pane = JBScrollPane(canvas)
        pane.setSize(50, 50)
        pane.doLayout()
        pane.viewport.doLayout()
        canvas.setZoom(DiagramZoom.MIN)
        pane.doLayout()
        pane.viewport.doLayout()
        pane.viewport.viewPosition = Point(40, 30)
        assertEquals(Point(40, 30), pane.viewport.viewPosition)
        button(e.component, "Fit")!!.doClick()
        assertEquals(DiagramZoom.MIN, canvas.zoom, 0.0)
        assertEquals(Point(0, 0), pane.viewport.viewPosition)
    }

    fun testToolbarFitScalesToViewportAndResetsScroll() {
        val e = open(RtlumeDiagramFile(oneBoxDiagram(Path.of("."), null)))
        val canvas = canvasOf(e.component)!!
        val pane = JBScrollPane(canvas)
        pane.setSize(50, 50)
        pane.doLayout()
        pane.viewport.doLayout()
        canvas.setZoom(4.0)
        pane.doLayout()
        pane.viewport.doLayout()
        pane.viewport.viewPosition = Point(100, 100)
        // the extent Fit sees is the one before the click; scrollbars may vanish once the view shrinks
        val ext = pane.viewport.extentSize
        button(e.component, "Fit")!!.doClick()
        assertEquals(DiagramZoom.fit(100.0, 100.0, ext.width, ext.height), canvas.zoom, 1e-9)
        assertEquals(Point(0, 0), pane.viewport.viewPosition)
    }

    fun testToolbarHundredPercentSetsZoomToOneAndKeepsTheCentre() {
        val e = open(RtlumeDiagramFile(oneBoxDiagram(Path.of("."), null)))
        val canvas = canvasOf(e.component)!!
        assertEquals(1.0, canvas.zoom, 0.0)
        canvas.setZoom(0.5)
        button(e.component, "100%")!!.doClick()
        assertEquals(1.0, canvas.zoom, 0.0)
        // in a scroll pane the point at the centre of the visible area stays at the centre
        val pane = JBScrollPane(canvas)
        pane.setSize(50, 50)
        pane.doLayout()
        pane.viewport.doLayout()
        canvas.setZoom(2.0)
        pane.doLayout()
        pane.viewport.doLayout()
        pane.viewport.viewPosition = Point(60, 60)
        val ext = pane.viewport.extentSize
        // same rounding as the product (anchoredOffset), so an odd half extent does not make this differ by one
        val expectedX = DiagramZoom.anchoredOffset(60, ext.width / 2, 2.0, 1.0) + ext.width / 2
        val expectedY = DiagramZoom.anchoredOffset(60, ext.height / 2, 2.0, 1.0) + ext.height / 2
        button(e.component, "100%")!!.doClick()
        assertEquals(1.0, canvas.zoom, 0.0)
        val pos = pane.viewport.viewPosition
        assertEquals(expectedX, pos.x + ext.width / 2)
        assertEquals(expectedY, pos.y + ext.height / 2)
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
