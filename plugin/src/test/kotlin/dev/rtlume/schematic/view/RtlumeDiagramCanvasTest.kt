package dev.rtlume.schematic.view

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.components.JBScrollPane
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.schematic.DotGraph
import dev.rtlume.schematic.DotNodeInfo
import dev.rtlume.schematic.DotPalette
import dev.rtlume.schematic.SchematicDot
import dev.rtlume.schematic.SchematicResult
import dev.rtlume.schematic.YosysNetlistParser
import dev.rtlume.schematic.YosysParseResult
import java.awt.Color
import java.awt.Cursor
import java.awt.Point
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.swing.JScrollPane
import javax.swing.JViewport
import javax.swing.SwingUtilities
import kotlin.math.ceil

/**
 * PLAN.md M23 D2b1. Headless: events are dispatched to the canvas directly, no window is shown.
 * Product navigation and hover are D2b2.
 */
class RtlumeDiagramCanvasTest : RtlumePlatformTestCase() {

    private val work = Path.of("/work")

    private fun res(path: String): String = javaClass.getResource("/schematic/view/$path")!!.readText()

    private fun graph(): DotGraph {
        val text = javaClass.getResource("/schematic/seq.json")!!.readText()
        val nl = (YosysNetlistParser.parse(text) as YosysParseResult.Ok).netlist
        return (SchematicDot.generate(nl.module("seq")!!, DotPalette.LIGHT) as SchematicResult.Ok).graph
    }

    private fun diagram(
        svg: String = res("schem.svg"),
        layout: DotLayout = DotLayoutParser.parse(res("schem.json"), res("schem.svg"))!!,
        nodes: Map<String, DotNodeInfo> = graph().nodes,
    ) = RtlumeDiagram("Schematic: seq", svg, layout, nodes, emptyList(), work, DotPalette.LIGHT)

    private class Fixture(val canvas: RtlumeDiagramCanvas, val hits: MutableList<DiagramTarget>)

    /** A canvas that already has a size, so the first fit has happened and zoom is what the test sets. */
    private fun fixture(d: RtlumeDiagram = diagram(), zoom: Double = 1.0): Fixture {
        val hits = mutableListOf<DiagramTarget>()
        val canvas = RtlumeDiagramCanvas { hits.add(it) }
        canvas.setSize(2000, 2000)
        canvas.setDiagram(d)
        canvas.setZoom(zoom)
        return Fixture(canvas, hits)
    }

    /** First node with a source position that has a box; returns its id. */
    private fun nodeWithSrc(d: RtlumeDiagram): DotNodeBox =
        d.layout.boxes.first { b -> d.nodes[b.id]?.let { diagramTarget(it, work) } != null }

    private fun mouse(c: RtlumeDiagramCanvas, id: Int, x: Int, y: Int): MouseEvent {
        val down = if (id == MouseEvent.MOUSE_RELEASED) 0 else InputEvent.BUTTON1_DOWN_MASK
        return MouseEvent(c, id, System.currentTimeMillis(), down, x, y, 1, false, MouseEvent.BUTTON1)
    }

    private fun click(c: RtlumeDiagramCanvas, x: Int, y: Int, dragTo: Int = 0) {
        c.dispatchEvent(mouse(c, MouseEvent.MOUSE_PRESSED, x, y))
        if (dragTo != 0) c.dispatchEvent(mouse(c, MouseEvent.MOUSE_DRAGGED, x + dragTo, y))
        c.dispatchEvent(mouse(c, MouseEvent.MOUSE_RELEASED, x + dragTo, y))
    }

    private fun centre(b: DotNodeBox, zoom: Double) =
        Point(((b.left + b.right) / 2 * zoom).toInt(), ((b.top + b.bottom) / 2 * zoom).toInt())

    private fun wheel(c: RtlumeDiagramCanvas, x: Int, y: Int, mods: Int, rotation: Int): MouseWheelEvent {
        val e = MouseWheelEvent(
            c, MouseEvent.MOUSE_WHEEL, System.currentTimeMillis(), mods, x, y, 0, false,
            MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, rotation,
        )
        c.dispatchEvent(e)
        return e
    }

    private fun inPane(c: RtlumeDiagramCanvas, w: Int, h: Int): JScrollPane {
        val pane = JBScrollPane(c)
        pane.setSize(w, h)
        layoutNow(pane)
        return pane
    }

    /** `validate()` does nothing without a peer (headless), so lay the tree out by hand. */
    private fun layoutNow(pane: JScrollPane) {
        pane.doLayout()
        pane.viewport.doLayout()
    }

    fun testPaintDrawsNonBackgroundPixels() {
        val f = fixture(zoom = 2.0)
        val d = diagram()
        val w = ceil(d.layout.width * 2).toInt()
        val h = ceil(d.layout.height * 2).toInt()
        assertEquals(w, f.canvas.preferredSize.width)
        assertEquals(h, f.canvas.preferredSize.height)
        f.canvas.setSize(w, h)
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        f.canvas.paint(g)
        g.dispose()
        val bg = Color.decode(DotPalette.LIGHT.background).rgb and 0xffffff
        var nonBg = 0
        for (y in 0 until h) for (x in 0 until w) if ((img.getRGB(x, y) and 0xffffff) != bg) nonBg++
        assertTrue("nonBg=$nonBg", nonBg > 0)
    }

    fun testClickAtZoomTwoNavigatesToTheNodeUnderTheMouse() {
        val d = diagram()
        val f = fixture(d, zoom = 2.0)
        val b = nodeWithSrc(d)
        val p = centre(b, 2.0)
        click(f.canvas, p.x, p.y)
        val expected = diagramTarget(d.nodes[b.id]!!, work)
        assertEquals(listOf(expected), f.hits)
    }

    fun testClickOnEmptySpaceDoesNothing() {
        val d = diagram()
        val f = fixture(d, zoom = 2.0)
        var empty: Point? = null
        var y = 0
        while (empty == null && y < d.layout.height.toInt()) {
            for (x in 0 until d.layout.width.toInt()) {
                if (d.layout.nodeAt(x.toDouble(), y.toDouble()) == null) {
                    empty = Point(x * 2, y * 2)
                    break
                }
            }
            y++
        }
        assertNotNull("fixture has no empty space", empty)
        click(f.canvas, empty!!.x, empty.y)
        assertTrue(f.hits.toString(), f.hits.isEmpty())
    }

    fun testNodeWithoutSrcDoesNotNavigate() {
        val d0 = diagram()
        val b = nodeWithSrc(d0)
        val d = diagram(nodes = d0.nodes + (b.id to d0.nodes[b.id]!!.copy(src = null)))
        val f = fixture(d)
        val p = centre(b, 1.0)
        click(f.canvas, p.x, p.y)
        assertTrue(f.hits.toString(), f.hits.isEmpty())
    }

    /**
     * `rtl_start` is the invisible FSM start marker: DotLayoutParser gives it no box (fsm.json), so there is nothing
     * to click. This pins the other half: a box whose id is not in the node table is not a hit.
     */
    fun testBoxMissingFromNodeTableDoesNotNavigate() {
        val fsm = DotLayoutParser.parse(res("fsm.json"), res("fsm.svg"))!!
        assertTrue(fsm.boxes.none { it.id == "rtl_start" })
        val d0 = diagram()
        val real = nodeWithSrc(d0)
        val ghost = DotNodeBox("rtl_start", real.left, real.top, real.right, real.bottom)
        val layout = DotLayout(listOf(ghost), d0.layout.width, d0.layout.height)
        val f = fixture(diagram(layout = layout, nodes = d0.nodes))
        val p = centre(ghost, 1.0)
        click(f.canvas, p.x, p.y)
        assertTrue(f.hits.toString(), f.hits.isEmpty())
    }

    fun testDragOfMoreThanFourPixelsIsNotAClick() {
        val d = diagram()
        val b = nodeWithSrc(d)
        val p = centre(b, 1.0)
        val three = fixture(d)
        click(three.canvas, p.x, p.y, dragTo = 3)
        assertEquals("3px drag is still a click", 1, three.hits.size)
        val five = fixture(d)
        click(five.canvas, p.x, p.y, dragTo = 5)
        assertTrue("5px drag is not a click", five.hits.isEmpty())
    }

    fun testCtrlWheelZoomsAndChangesPreferredSize() {
        val c = RtlumeDiagramCanvas { }
        val pane = inPane(c, 150, 100)
        c.setDiagram(diagram())
        layoutNow(pane)
        val before = c.zoom
        val sizeBefore = c.preferredSize
        val e = wheel(c, 10, 10, InputEvent.CTRL_DOWN_MASK, -3)
        assertTrue(e.isConsumed)
        assertEquals(DiagramZoom.step(before, -3), c.zoom, 1e-9)
        assertTrue(c.zoom > before)
        assertTrue(c.preferredSize.width > sizeBefore.width)
        assertEquals(ceil(diagram().layout.width * c.zoom).toInt(), c.preferredSize.width)
        val metaBefore = c.zoom
        wheel(c, 10, 10, InputEvent.META_DOWN_MASK, 1)
        assertTrue(c.zoom < metaBefore)
    }

    fun testCtrlWheelKeepsThePointUnderTheMouse() {
        val c = RtlumeDiagramCanvas { }
        val pane = inPane(c, 150, 100)
        c.setDiagram(diagram())
        c.setZoom(2.0)
        layoutNow(pane)
        val vp = c.parent as JViewport
        vp.viewPosition = Point(40, 20)
        val start = vp.viewPosition
        assertEquals(Point(40, 20), start)
        val old = c.zoom
        val mx = 100
        val my = 50
        wheel(c, mx, my, InputEvent.CTRL_DOWN_MASK, -2)
        val maxX = maxOf(0, vp.viewSize.width - vp.extentSize.width)
        val maxY = maxOf(0, vp.viewSize.height - vp.extentSize.height)
        val ex = DiagramZoom.anchoredOffset(start.x, mx - start.x, old, c.zoom).coerceAtMost(maxX)
        val ey = DiagramZoom.anchoredOffset(start.y, my - start.y, old, c.zoom).coerceAtMost(maxY)
        assertTrue(c.zoom > old)
        assertTrue("offset must move", ex != start.x || ey != start.y)
        assertFalse("view must have scrolled", start == vp.viewPosition)
        assertEquals(Point(ex, ey), vp.viewPosition)
    }

    fun testWheelWithoutModifierDoesNotZoomAndReachesTheScrollPane() {
        val c = RtlumeDiagramCanvas { }
        val pane = inPane(c, 150, 100)
        c.setDiagram(diagram())
        val seen = mutableListOf<MouseWheelEvent>()
        pane.addMouseWheelListener { seen.add(it) }
        val before = c.zoom
        wheel(c, 10, 10, 0, 2)
        assertEquals(before, c.zoom, 0.0)
        assertEquals(1, seen.size)
        val fwd = seen[0]
        assertSame(pane, fwd.source)
        val p = SwingUtilities.convertPoint(c, Point(10, 10), pane)
        assertEquals(p.x, fwd.x)
        assertEquals(p.y, fwd.y)
        assertEquals(2, fwd.wheelRotation)
    }

    fun testPreciseWheelBelowOneNotchStillZooms() {
        val f = fixture()
        val before = f.canvas.zoom
        val e = MouseWheelEvent(
            f.canvas, MouseEvent.MOUSE_WHEEL, System.currentTimeMillis(), InputEvent.CTRL_DOWN_MASK, 10, 10, 10, 10, 0, false,
            MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, 0, 0.3,
        )
        f.canvas.dispatchEvent(e)
        assertEquals(0, e.wheelRotation)
        assertTrue(e.isConsumed)
        assertEquals(DiagramZoom.step(before, 0.3), f.canvas.zoom, 1e-9)
        assertTrue(f.canvas.zoom < before)
    }

    fun testCtrlWheelZoomInAtTheFarCornerIsNotCutOffByTheOldContentSize() {
        val c = RtlumeDiagramCanvas { }
        val pane = inPane(c, 150, 100)
        c.setDiagram(diagram())
        c.setZoom(1.0)
        layoutNow(pane)
        val vp = c.parent as JViewport
        val ext = vp.extentSize
        vp.viewPosition = Point(vp.viewSize.width - ext.width, vp.viewSize.height - ext.height)
        val start = vp.viewPosition
        val old = c.zoom
        val mx = start.x + ext.width - 1
        val my = start.y + ext.height - 1
        wheel(c, mx, my, InputEvent.CTRL_DOWN_MASK, -3)
        val ex = DiagramZoom.anchoredOffset(start.x, mx - start.x, old, c.zoom)
        assertTrue("target must lie beyond the old max", ex > start.x)
        assertEquals(minOf(ex, vp.viewSize.width - ext.width), vp.viewPosition.x)
        assertTrue(vp.viewPosition.x > start.x)
    }

    fun testCtrlWheelZoomOutClampsToTheNewMaximum() {
        val c = RtlumeDiagramCanvas { }
        val pane = inPane(c, 150, 100)
        c.setDiagram(diagram())
        c.setZoom(2.0)
        layoutNow(pane)
        val vp = c.parent as JViewport
        val ext = vp.extentSize
        vp.viewPosition = Point(vp.viewSize.width - ext.width, vp.viewSize.height - ext.height)
        val start = vp.viewPosition
        assertTrue(start.x > 0 && start.y > 0)
        wheel(c, start.x, start.y, InputEvent.META_DOWN_MASK, 3)
        val maxX = maxOf(0, vp.viewSize.width - vp.extentSize.width)
        val maxY = maxOf(0, vp.viewSize.height - vp.extentSize.height)
        assertTrue("x=${vp.viewPosition.x} max=$maxX", vp.viewPosition.x in 0..maxX)
        assertTrue("y=${vp.viewPosition.y} max=$maxY", vp.viewPosition.y in 0..maxY)
    }

    fun testDragPansTheViewportWithoutJitter() {
        val c = RtlumeDiagramCanvas { }
        val pane = inPane(c, 150, 100)
        c.setDiagram(diagram())
        c.setZoom(2.0)
        layoutNow(pane)
        val vp = c.parent as JViewport
        vp.viewPosition = Point(100, 50)
        assertEquals(Point(100, 50), vp.viewPosition)
        c.dispatchEvent(mouse(c, MouseEvent.MOUSE_PRESSED, 200, 120))
        c.dispatchEvent(mouse(c, MouseEvent.MOUSE_DRAGGED, 170, 110))
        assertEquals(Point(130, 60), vp.viewPosition)
        // The mouse did not move on screen but the view did: the same spot is now canvas (200,120).
        c.dispatchEvent(mouse(c, MouseEvent.MOUSE_DRAGGED, 200, 120))
        assertEquals(Point(130, 60), vp.viewPosition)
        val max = vp.viewSize.width - vp.extentSize.width
        assertTrue(max > 130)
        c.dispatchEvent(mouse(c, MouseEvent.MOUSE_DRAGGED, -4770, 130))
        assertEquals(max, vp.viewPosition.x)
        c.dispatchEvent(mouse(c, MouseEvent.MOUSE_RELEASED, -4770, 130))
    }

    fun testDragWithinTheSlopDoesNotPan() {
        val c = RtlumeDiagramCanvas { }
        val pane = inPane(c, 150, 100)
        c.setDiagram(diagram())
        c.setZoom(2.0)
        layoutNow(pane)
        val vp = c.parent as JViewport
        vp.viewPosition = Point(100, 50)
        c.dispatchEvent(mouse(c, MouseEvent.MOUSE_PRESSED, 200, 120))
        c.dispatchEvent(mouse(c, MouseEvent.MOUSE_DRAGGED, 196, 120))
        assertEquals("a hand tremor during a click must not scroll", Point(100, 50), vp.viewPosition)
        c.dispatchEvent(mouse(c, MouseEvent.MOUSE_DRAGGED, 195, 120))
        assertEquals("5px is a drag", Point(105, 50), vp.viewPosition)
        c.dispatchEvent(mouse(c, MouseEvent.MOUSE_RELEASED, 195, 120))
    }

    fun testDragCannotPanPastTheTopLeft() {
        val c = RtlumeDiagramCanvas { }
        val pane = inPane(c, 150, 100)
        c.setDiagram(diagram())
        c.setZoom(2.0)
        layoutNow(pane)
        val vp = c.parent as JViewport
        vp.viewPosition = Point(0, 0)
        c.dispatchEvent(mouse(c, MouseEvent.MOUSE_PRESSED, 100, 60))
        c.dispatchEvent(mouse(c, MouseEvent.MOUSE_DRAGGED, 130, 90))
        assertEquals(Point(0, 0), vp.viewPosition)
        c.dispatchEvent(mouse(c, MouseEvent.MOUSE_RELEASED, 130, 90))
    }

    fun testRenderIsSizedByTheDiagramNotTheComponent() {
        val f = fixture(zoom = 2.0)
        val d = diagram()
        val w = ceil(d.layout.width * 2).toInt()
        val h = ceil(d.layout.height * 2).toInt()
        val img = BufferedImage(2000, 2000, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        f.canvas.paint(g)
        g.dispose()
        val bg = Color.decode(DotPalette.LIGHT.background).rgb and 0xffffff
        var outside = 0
        var rightHalf = 0
        for (y in 0 until 2000) for (x in 0 until 2000) if ((img.getRGB(x, y) and 0xffffff) != bg) {
            if (x >= w || y >= h) outside++
            if (x >= w / 2 + 5 && x < w) rightHalf++
        }
        assertEquals(0, outside)
        assertTrue("diagram must reach the right half at 2x", rightHalf > 0)
    }

    fun testSetDiagramKeepsUserZoom() {
        val f = fixture(zoom = 2.5)
        f.canvas.setDiagram(diagram())
        assertEquals(2.5, f.canvas.zoom, 0.0)
    }

    fun testSetDiagramInALaidOutPaneFitsAtOnce() {
        val c = RtlumeDiagramCanvas { }
        inPane(c, 150, 100)
        val d = diagram()
        c.setDiagram(d)
        val ext = (c.parent as JViewport).extentSize
        assertEquals(DiagramZoom.fit(d.layout.width, d.layout.height, ext.width, ext.height), c.zoom, 1e-9)
    }

    private fun button(c: RtlumeDiagramCanvas, id: Int, x: Int, y: Int, button: Int, down: Int): MouseEvent =
        MouseEvent(c, id, System.currentTimeMillis(), down, x, y, 1, false, button)

    fun testRightAndMiddleButtonAreNotClicks() {
        val d = diagram()
        val f = fixture(d)
        val p = centre(nodeWithSrc(d), 1.0)
        for ((btn, mask) in listOf(MouseEvent.BUTTON3 to InputEvent.BUTTON3_DOWN_MASK, MouseEvent.BUTTON2 to InputEvent.BUTTON2_DOWN_MASK)) {
            f.canvas.dispatchEvent(button(f.canvas, MouseEvent.MOUSE_PRESSED, p.x, p.y, btn, mask))
            f.canvas.dispatchEvent(button(f.canvas, MouseEvent.MOUSE_RELEASED, p.x, p.y, btn, 0))
        }
        assertTrue(f.hits.toString(), f.hits.isEmpty())
    }

    fun testClickSlopBoundaries() {
        val d = diagram()
        val p = centre(nodeWithSrc(d), 1.0)
        val four = fixture(d)
        click(four.canvas, p.x, p.y, dragTo = 4)
        assertEquals("4px drag is still a click", 1, four.hits.size)

        val back = fixture(d)
        back.canvas.dispatchEvent(mouse(back.canvas, MouseEvent.MOUSE_PRESSED, p.x, p.y))
        back.canvas.dispatchEvent(mouse(back.canvas, MouseEvent.MOUSE_DRAGGED, p.x + 10, p.y))
        back.canvas.dispatchEvent(mouse(back.canvas, MouseEvent.MOUSE_DRAGGED, p.x, p.y))
        back.canvas.dispatchEvent(mouse(back.canvas, MouseEvent.MOUSE_RELEASED, p.x, p.y))
        assertTrue("dragging out and back is not a click", back.hits.isEmpty())

        click(back.canvas, p.x, p.y)
        assertEquals("a clean click after a drag counts", 1, back.hits.size)
    }

    fun testClickInAScrolledViewportUsesViewCoordinates() {
        val d = diagram()
        val hits = mutableListOf<DiagramTarget>()
        val canvas = RtlumeDiagramCanvas { hits.add(it) }
        val pane = inPane(canvas, 150, 100)
        canvas.setDiagram(d)
        canvas.setZoom(2.0)
        layoutNow(pane)
        val vp = canvas.parent as JViewport
        vp.viewPosition = Point(200, 60)
        assertEquals(Point(200, 60), vp.viewPosition)
        val b = d.layout.boxes.first { b ->
            val info = d.nodes[b.id]
            val p = centre(b, 2.0)
            info != null && diagramTarget(info, work) != null && d.layout.nodeAt((p.x - 200) / 2.0, (p.y - 60) / 2.0) != b.id
        }
        val p = centre(b, 2.0)
        click(canvas, p.x, p.y)
        assertEquals(listOf(diagramTarget(d.nodes[b.id]!!, work)), hits)
    }

    fun testBrokenSvgDoesNotThrowAndStillPaints() {
        val f = fixture(diagram(svg = "this is not an svg"))
        val img = BufferedImage(100, 60, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        f.canvas.setSize(100, 60)
        f.canvas.paint(g)
        g.dispose()
        assertEquals(DotPalette.LIGHT.background.lowercase(), String.format("#%06x", img.getRGB(99, 59) and 0xffffff))
    }

    fun testFirstFitAppliesOnceAndResizeDoesNotOverrideUserZoom() {
        val d = diagram()
        val c = RtlumeDiagramCanvas { }
        c.setDiagram(d)
        assertEquals("no size yet, no fit", 1.0, c.zoom, 0.0)
        val pane = inPane(c, 150, 100)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        val vp = c.parent as JViewport
        val ext = vp.extentSize
        assertTrue("viewport has a size", ext.width > 0 && ext.height > 0)
        assertEquals(DiagramZoom.fit(d.layout.width, d.layout.height, ext.width, ext.height), c.zoom, 1e-9)
        assertTrue(c.zoom < 1.0)
        c.setZoom(1.5)
        pane.setSize(500, 400)
        layoutNow(pane)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        pane.setSize(120, 90)
        layoutNow(pane)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(1.5, c.zoom, 0.0)
    }

    // ---- D2b2: no viewport ----

    fun testActualSizeAndFitAndResetScrollWithoutViewport() {
        val d = diagram()
        val f = fixture(d)
        assertNull(f.canvas.parent)
        f.canvas.setZoom(0.5)
        f.canvas.actualSize()
        assertEquals(1.0, f.canvas.zoom, 0.0)
        f.canvas.setSize(50, 50)
        f.canvas.setZoom(2.0)
        val expected = DiagramZoom.fit(d.layout.width, d.layout.height, 50, 50)
        f.canvas.fitAndResetScroll()
        assertEquals(expected, f.canvas.zoom, 1e-9)
    }

    // ---- D2b2: hover ----

    private fun move(c: RtlumeDiagramCanvas, x: Int, y: Int) {
        c.dispatchEvent(MouseEvent(c, MouseEvent.MOUSE_MOVED, System.currentTimeMillis(), 0, x, y, 0, false))
    }

    private fun tip(c: RtlumeDiagramCanvas, x: Int, y: Int): String? =
        c.getToolTipText(MouseEvent(c, MouseEvent.MOUSE_MOVED, System.currentTimeMillis(), 0, x, y, 0, false))

    fun testHoverOnNodeWithSrcGivesHandCursorAndTooltip() {
        val d = diagram()
        val f = fixture(d, zoom = 2.0)
        val b = nodeWithSrc(d)
        val p = centre(b, 2.0)
        move(f.canvas, p.x, p.y)
        assertEquals(Cursor.HAND_CURSOR, f.canvas.cursor.type)
        assertEquals(diagramTooltip(d.nodes[b.id]!!), tip(f.canvas, p.x, p.y))
    }

    fun testHoverOnNodeWithoutSrcKeepsCursorButStillHasTooltip() {
        val d0 = diagram()
        val b = nodeWithSrc(d0)
        val info = d0.nodes[b.id]!!.copy(src = null, type = "leaf")
        val d = diagram(nodes = d0.nodes + (b.id to info))
        val f = fixture(d)
        val p = centre(b, 1.0)
        move(f.canvas, p.x, p.y)
        assertEquals(Cursor.DEFAULT_CURSOR, f.canvas.cursor.type)
        assertEquals("${info.name} : leaf", tip(f.canvas, p.x, p.y))
    }

    fun testHoverOnNodeWithUnparsableSrcKeepsCursorButStillHasTooltip() {
        val d0 = diagram()
        val b = nodeWithSrc(d0)
        val info = d0.nodes[b.id]!!.copy(src = "garbage")
        val d = diagram(nodes = d0.nodes + (b.id to info))
        val f = fixture(d)
        val p = centre(b, 1.0)
        move(f.canvas, p.x, p.y)
        assertEquals(Cursor.DEFAULT_CURSOR, f.canvas.cursor.type)
        assertEquals(diagramTooltip(info), tip(f.canvas, p.x, p.y))
    }

    fun testHoverLeavingTheNodeRestoresCursorAndDropsTooltip() {
        val d = diagram()
        val f = fixture(d)
        val b = nodeWithSrc(d)
        val p = centre(b, 1.0)
        move(f.canvas, p.x, p.y)
        assertEquals(Cursor.HAND_CURSOR, f.canvas.cursor.type)
        move(f.canvas, -1, -1)
        assertEquals(Cursor.DEFAULT_CURSOR, f.canvas.cursor.type)
        assertNull(tip(f.canvas, -1, -1))
        move(f.canvas, p.x, p.y)
        assertEquals(Cursor.HAND_CURSOR, f.canvas.cursor.type)
        f.canvas.dispatchEvent(MouseEvent(f.canvas, MouseEvent.MOUSE_EXITED, System.currentTimeMillis(), 0, -1, -1, 0, false))
        assertEquals(Cursor.DEFAULT_CURSOR, f.canvas.cursor.type)
    }

    fun testHoverOnBoxMissingFromNodeTableHasNoCursorOrTooltip() {
        val d0 = diagram()
        val b = nodeWithSrc(d0)
        val d = diagram(nodes = d0.nodes - b.id)
        val f = fixture(d)
        val p = centre(b, 1.0)
        move(f.canvas, p.x, p.y)
        assertEquals(Cursor.DEFAULT_CURSOR, f.canvas.cursor.type)
        assertNull(tip(f.canvas, p.x, p.y))
    }
}
