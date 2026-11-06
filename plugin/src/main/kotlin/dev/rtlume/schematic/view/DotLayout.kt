package dev.rtlume.schematic.view

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Bounding box of one dot node in SVG user coordinates (y points down). */
data class DotNodeBox(val id: String, val left: Double, val top: Double, val right: Double, val bottom: Double) {
    val area: Double get() = (right - left) * (bottom - top)
}

/**
 * Node boxes of a laid-out dot graph, for hit-testing a click in the rendered SVG (PLAN.md M23 D2).
 * [width] and [height] are the third and fourth values of the SVG `viewBox`.
 */
class DotLayout(val boxes: List<DotNodeBox>, val width: Double, val height: Double) {

    /** Id of the node whose box contains the point (edges count as inside); the smallest box wins on overlap. */
    fun nodeAt(x: Double, y: Double): String? {
        var best: DotNodeBox? = null
        for (b in boxes) {
            if (x < b.left || x > b.right || y < b.top || y > b.bottom) continue
            if (best == null || b.area < best.area) best = b
        }
        return best?.id
    }
}

/**
 * Builds a [DotLayout] from `dot -Tjson` and `dot -Tsvg` output of the same graph.
 *
 * `-Tjson` gives node centres (`pos`) and sizes in points with y pointing up. The SVG root group carries
 * `translate(tx ty)` (which includes `pad`), so `svg_x = x + tx` and `svg_y = ty - y`. Both numbers are read from
 * the SVG instead of being assumed, because the translate depends on `pad` (14.4/51.4 for our `pad=0.2` graphs,
 * 4/41 for the default).
 *
 * `scale` is not handled: the generators never set `size` or `ratio`, so it is always 1.
 */
object DotLayoutParser {

    private val TRANSLATE = Regex("""translate\(\s*(-?[\d.]+)\s+(-?[\d.]+)\s*\)""")
    private val GRAPH_GROUP = Regex("""<g\b[^>]*\bclass="graph"[^>]*>""")
    private val VIEW_BOX = Regex("""viewBox="\s*(-?[\d.]+)\s+(-?[\d.]+)\s+(-?[\d.]+)\s+(-?[\d.]+)\s*"""")

    /**
     * Null when the JSON is invalid, a `pos` is malformed, or the SVG lacks the graph translate or the viewBox.
     * Objects whose `style` is exactly `invis` (the FSM start marker) get no box: an invisible node must not
     * block a click on a visible one underneath it.
     */
    fun parse(json: String, svg: String): DotLayout? {
        val (tx, ty) = translate(svg) ?: return null
        val (w, h) = viewSize(svg) ?: return null
        val root = try {
            JsonParser.parseString(json) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return null
        val objects = root.get("objects")
        val boxes = ArrayList<DotNodeBox>()
        if (objects != null && !objects.isJsonNull) {
            val arr = if (objects.isJsonArray) objects.asJsonArray else return null
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val name = string(obj.get("name")) ?: continue
                if (string(obj.get("style")) == "invis") continue
                val pos = obj.get("pos") ?: continue
                val wIn = obj.get("width") ?: continue
                val hIn = obj.get("height") ?: continue
                val xy = parsePos(string(pos) ?: return null) ?: return null
                val nodeW = (string(wIn)?.toDoubleOrNull() ?: return null) * 72.0
                val nodeH = (string(hIn)?.toDoubleOrNull() ?: return null) * 72.0
                val cx = xy.first + tx
                val cy = ty - xy.second
                boxes += DotNodeBox(name, cx - nodeW / 2, cy - nodeH / 2, cx + nodeW / 2, cy + nodeH / 2)
            }
        }
        return DotLayout(boxes, w, h)
    }

    private fun string(e: JsonElement?): String? =
        if (e != null && e.isJsonPrimitive) e.asJsonPrimitive.asString else null

    private fun parsePos(pos: String): Pair<Double, Double>? {
        val parts = pos.trim().split(',')
        if (parts.size != 2) return null
        val x = parts[0].trim().toDoubleOrNull() ?: return null
        val y = parts[1].trim().toDoubleOrNull() ?: return null
        return x to y
    }

    private fun translate(svg: String): Pair<Double, Double>? {
        val g = GRAPH_GROUP.find(svg)?.value ?: return null
        val m = TRANSLATE.find(g) ?: return null
        val x = m.groupValues[1].toDoubleOrNull() ?: return null
        val y = m.groupValues[2].toDoubleOrNull() ?: return null
        return x to y
    }

    private fun viewSize(svg: String): Pair<Double, Double>? {
        val m = VIEW_BOX.find(svg) ?: return null
        val w = m.groupValues[3].toDoubleOrNull() ?: return null
        val h = m.groupValues[4].toDoubleOrNull() ?: return null
        return w to h
    }
}
