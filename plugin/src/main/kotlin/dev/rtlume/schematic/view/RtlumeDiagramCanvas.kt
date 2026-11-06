package dev.rtlume.schematic.view

import com.github.weisj.jsvg.SVGDocument
import com.github.weisj.jsvg.parser.LoaderContext
import com.github.weisj.jsvg.parser.SVGLoader
import com.github.weisj.jsvg.view.ViewBox
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.ui.UIUtil
import dev.rtlume.schematic.DotNodeInfo
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.io.ByteArrayInputStream
import javax.swing.JComponent
import javax.swing.JScrollPane
import javax.swing.JViewport
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import kotlin.math.ceil
import kotlin.math.hypot

/**
 * Draws one laid-out diagram with JSVG (PLAN.md M23 D2). Lives in a scroll pane and is the scrolled view:
 * wheel and mouse listeners are on this component, so `e.x` is a view coordinate.
 */
class RtlumeDiagramCanvas(private val navigate: (DiagramTarget) -> Unit) : JComponent() {

    private var diagram: RtlumeDiagram? = null
    private var document: SVGDocument? = null

    var zoom: Double = 1.0
        private set

    /** True once the first fit has been applied; later resizes never touch the zoom again. */
    private var fitted = false

    private var pressPoint: Point? = null
    private var pressViewPosition: Point? = null
    private var maxDrag = 0.0

    init {
        val mouse = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                pressPoint = inViewport(e)
                pressViewPosition = (parent as? JViewport)?.viewPosition
                maxDrag = 0.0
            }

            override fun mouseDragged(e: MouseEvent) {
                val start = pressPoint ?: return
                val cur = inViewport(e)
                val dx = start.x - cur.x
                val dy = start.y - cur.y
                maxDrag = maxOf(maxDrag, hypot(dx.toDouble(), dy.toDouble()))
                val vp = parent as? JViewport ?: return
                val origin = pressViewPosition ?: return
                if (maxDrag > CLICK_SLOP) {
                    vp.viewPosition = clampedPosition(vp, origin.x + dx, origin.y + dy)
                }
            }

            override fun mouseReleased(e: MouseEvent) {
                val start = pressPoint ?: return
                pressPoint = null
                val cur = inViewport(e)
                val dist = maxOf(maxDrag, hypot((start.x - cur.x).toDouble(), (start.y - cur.y).toDouble()))
                if (dist > CLICK_SLOP) return
                click(e.x, e.y)
            }

            override fun mouseMoved(e: MouseEvent) {
                updateCursor(e.x, e.y)
            }

            override fun mouseExited(e: MouseEvent) {
                cursor = Cursor.getDefaultCursor()
            }
        }
        ToolTipManager.sharedInstance().registerComponent(this)
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        addMouseWheelListener { e -> onWheel(e) }
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                applyFirstFit()
            }
        })
    }

    fun setDiagram(d: RtlumeDiagram) {
        diagram = d
        val doc = try {
            SVGLoader().load(ByteArrayInputStream(d.svg.toByteArray(Charsets.UTF_8)), null, LoaderContext.createDefault())
        } catch (e: Exception) {
            LOG.warn(e)
            null
        }
        // JSVG returns null for bad input instead of throwing, so this is the usual failure path.
        if (doc == null) LOG.warn("JSVG could not load the diagram: ${d.title}")
        document = doc
        revalidate()
        repaint()
        applyFirstFit()
    }

    override fun addNotify() {
        super.addNotify()
        applyFirstFit()
    }

    override fun getPreferredSize(): Dimension {
        if (isPreferredSizeSet) return super.getPreferredSize()
        val d = diagram ?: return super.getPreferredSize()
        return Dimension(ceil(d.layout.width * zoom).toInt(), ceil(d.layout.height * zoom).toInt())
    }

    /** Sets the zoom, clamped; with [anchor] (a view coordinate) the document point under it stays put. */
    fun setZoom(newZoom: Double, anchor: Point? = null) {
        val old = zoom
        val z = DiagramZoom.clamp(newZoom)
        if (z == old) return
        val vp = parent as? JViewport
        val before = vp?.viewPosition
        zoom = z
        revalidate()
        repaint()
        if (vp != null && before != null && anchor != null) {
            // Give the component its new size first, or the new position is cut off by the old content size.
            // doLayout, not validate: it lays out right now and does not need a peer.
            (SwingUtilities.getAncestorOfClass(JScrollPane::class.java, this) as? JScrollPane)?.doLayout()
            vp.doLayout()
            val x = DiagramZoom.anchoredOffset(before.x, anchor.x - before.x, old, z)
            val y = DiagramZoom.anchoredOffset(before.y, anchor.y - before.y, old, z)
            vp.viewPosition = clampedPosition(vp, x, y)
        }
    }

    /** Fits the whole diagram into the visible area. */
    fun fitToView() {
        val d = diagram ?: return
        val size = visibleSize()
        setZoom(DiagramZoom.fit(d.layout.width, d.layout.height, size.width, size.height))
    }

    private fun visibleSize(): Dimension = (parent as? JViewport)?.extentSize ?: size

    private fun applyFirstFit() {
        if (fitted || diagram == null) return
        val size = visibleSize()
        if (size.width <= 0 || size.height <= 0) return
        fitted = true
        fitToView()
    }

    private fun inViewport(e: MouseEvent): Point {
        val vp = parent as? JViewport ?: return e.point
        return SwingUtilities.convertPoint(this, e.point, vp)
    }

    private fun clampedPosition(vp: JViewport, x: Int, y: Int): Point {
        val view = vp.viewSize
        val ext = vp.extentSize
        return Point(x.coerceIn(0, maxOf(0, view.width - ext.width)), y.coerceIn(0, maxOf(0, view.height - ext.height)))
    }

    private fun onWheel(e: MouseWheelEvent) {
        if (!(e.isControlDown || e.isMetaDown)) {
            // This listener stops the event from bubbling, so hand it to the scroll pane ourselves.
            val pane = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, this) as? JScrollPane ?: return
            pane.dispatchEvent(SwingUtilities.convertMouseEvent(this, e, pane))
            return
        }
        e.consume()
        // preciseWheelRotation: wheelRotation is 0 for the partial notches of a trackpad.
        setZoom(DiagramZoom.step(zoom, e.preciseWheelRotation), Point(e.x, e.y))
    }

    /** Fit, then scroll to the top left. The reset also happens when the zoom did not change (L4). */
    fun fitAndResetScroll() {
        fitToView()
        resetScroll()
    }

    /** 100%, keeping the document point at the middle of the visible area in place; without a viewport just zoom. */
    fun actualSize() {
        val vp = parent as? JViewport
        if (vp == null) {
            setZoom(1.0)
            return
        }
        val pos = vp.viewPosition
        val ext = vp.extentSize
        setZoom(1.0, Point(pos.x + ext.width / 2, pos.y + ext.height / 2))
    }

    private fun resetScroll() {
        val vp = parent as? JViewport ?: return
        (SwingUtilities.getAncestorOfClass(JScrollPane::class.java, this) as? JScrollPane)?.doLayout()
        vp.doLayout()
        vp.viewPosition = Point(0, 0)
    }

    /** The node table entry under a view coordinate, or null when there is no node or it is not in the table. */
    private fun infoAt(viewX: Int, viewY: Int): DotNodeInfo? {
        val d = diagram ?: return null
        val id = d.layout.nodeAt(viewX / zoom, viewY / zoom) ?: return null
        return d.nodes[id]
    }

    private fun updateCursor(viewX: Int, viewY: Int) {
        val d = diagram
        val info = infoAt(viewX, viewY)
        val clickable = d != null && info != null && diagramTarget(info, d.workDirectory) != null
        cursor = if (clickable) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
    }

    override fun getToolTipText(e: MouseEvent): String? = infoAt(e.x, e.y)?.let { diagramTooltip(it) }

    private fun click(viewX: Int, viewY: Int) {
        val d = diagram ?: return
        val id = d.layout.nodeAt(viewX / zoom, viewY / zoom) ?: return
        val info = d.nodes[id] ?: return
        val target = diagramTarget(info, d.workDirectory) ?: return
        navigate(target)
    }

    override fun paintComponent(g: Graphics) {
        val d = diagram ?: return
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = parseColor(d.palette.background)
            g2.fillRect(0, 0, width, height)
            val doc = document
            if (doc == null) {
                g2.color = UIUtil.getLabelForeground()
                g2.drawString("The diagram could not be rendered.", 8, 20)
                return
            }
            val w = (d.layout.width * zoom).toFloat()
            val h = (d.layout.height * zoom).toFloat()
            doc.render(this, g2, ViewBox(0f, 0f, w, h))
        } finally {
            g2.dispose()
        }
    }

    private fun parseColor(hex: String): Color = try {
        Color.decode(hex)
    } catch (e: NumberFormatException) {
        Color.WHITE
    }

    private companion object {
        val LOG = Logger.getInstance(RtlumeDiagramCanvas::class.java)

        /** A press-to-release distance above this many pixels is a drag, not a click. */
        const val CLICK_SLOP = 4.0
    }
}
