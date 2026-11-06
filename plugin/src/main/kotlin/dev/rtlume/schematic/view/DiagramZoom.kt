package dev.rtlume.schematic.view

import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Zoom arithmetic of the diagram viewer (PLAN.md M23 D2). Pure, so it can be tested without a component. */
object DiagramZoom {
    const val MIN = 0.1
    const val MAX = 4.0

    private const val NOTCH = 1.1

    fun clamp(z: Double): Double = if (z.isNaN()) 1.0 else z.coerceIn(MIN, MAX)

    /** Each wheel notch multiplies by 1.1; a negative [notches] (wheel up) zooms in. */
    fun step(z: Double, notches: Int): Double = step(z, notches.toDouble())

    /** Same as the Int overload, for precise wheels (trackpads) that report fractions of a notch. */
    fun step(z: Double, notches: Double): Double = clamp(z * NOTCH.pow(-notches))

    /**
     * Zoom that fits the whole document into the view, never magnifying beyond 1.0. Any size <= 0 gives 1.0.
     * A document too large for even [MIN] is clamped to [MIN]; the whole document then does not fit in the view.
     */
    fun fit(docW: Double, docH: Double, viewW: Int, viewH: Int): Double {
        if (docW <= 0.0 || docH <= 0.0 || viewW <= 0 || viewH <= 0) return 1.0
        return clamp(min(1.0, min(viewW / docW, viewH / docH)))
    }

    /**
     * New scroll offset (one axis) after a zoom change, such that the document point under [mouse]
     * stays put. Never negative.
     *
     * [mouse] is relative to the top-left corner of the viewport, NOT a component coordinate. For a listener on the
     * scrolled view, `e.x` already contains the scroll offset, so passing it directly counts the offset twice.
     * With `vp = viewport.viewPosition`, call it as `anchoredOffset(vp.x, e.x - vp.x, old, new)`.
     */
    fun anchoredOffset(viewOffset: Int, mouse: Int, oldZoom: Double, newZoom: Double): Int {
        if (oldZoom <= 0.0) return maxOf(0, viewOffset)
        return maxOf(0, ((viewOffset + mouse) * (newZoom / oldZoom) - mouse).roundToInt())
    }
}
