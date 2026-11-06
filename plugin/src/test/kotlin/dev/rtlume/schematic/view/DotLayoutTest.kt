package dev.rtlume.schematic.view

import com.google.gson.JsonParser
import dev.rtlume.schematic.DotGraph
import dev.rtlume.schematic.DotPalette
import dev.rtlume.schematic.SchematicDot
import dev.rtlume.schematic.SchematicResult
import dev.rtlume.schematic.YosysNetlistParser
import dev.rtlume.schematic.YosysParseResult
import dev.rtlume.schematic.fsm.FsmDecodeResult
import dev.rtlume.schematic.fsm.FsmDot
import dev.rtlume.schematic.fsm.YosysFsmDecoder
import junit.framework.TestCase

/** PLAN.md M23-D1: dot layout parsing. Fixtures in resources/schematic/view were captured with real dot (see CAPTURE.md). */
class DotLayoutTest : TestCase() {

    private fun res(path: String): String = javaClass.getResource("/schematic/view/$path")!!.readText()

    private fun schematicGraph(): DotGraph {
        val text = javaClass.getResource("/schematic/seq.json")!!.readText()
        val nl = (YosysNetlistParser.parse(text) as YosysParseResult.Ok).netlist
        return (SchematicDot.generate(nl.module("seq")!!, DotPalette.LIGHT) as SchematicResult.Ok).graph
    }

    private fun fsmGraph(): DotGraph {
        val text = javaClass.getResource("/schematic/fsm/enum_fsm.json")!!.readText()
        val mod = JsonParser.parseString(text).asJsonObject.getAsJsonObject("modules").getAsJsonObject("fsm")
        val machine = (YosysFsmDecoder.decode(mod).first() as FsmDecodeResult.Ok).machine
        return FsmDot.generate(machine, DotPalette.LIGHT)
    }

    private fun layout(name: String): DotLayout = DotLayoutParser.parse(res("$name.json"), res("$name.svg"))!!

    private fun svgOf(translate: String, viewBox: String = "0.00 0.00 100.00 50.00") =
        """<svg width="100pt" height="50pt" viewBox="$viewBox" xmlns="http://www.w3.org/2000/svg">
<g id="graph0" class="graph" transform="scale(1 1) rotate(0) translate($translate)">
<title>g</title>
</g>
</svg>"""

    private fun jsonOf(vararg objects: String) = """{"name":"g","objects":[${objects.joinToString(",")}]}"""

    private fun node(name: String, pos: String, w: String, h: String) =
        """{"_gvid":0,"name":"$name","pos":"$pos","width":"$w","height":"$h"}"""

    private fun assertBox(b: DotNodeBox, l: Double, t: Double, r: Double, bt: Double, tol: Double = 0.0001) {
        assertEquals("left", l, b.left, tol)
        assertEquals("top", t, b.top, tol)
        assertEquals("right", r, b.right, tol)
        assertEquals("bottom", bt, b.bottom, tol)
    }

    private fun assertEveryNodeFindsItself(graph: DotGraph, layout: DotLayout) {
        assertTrue(graph.nodes.isNotEmpty())
        for (id in graph.nodes.keys) {
            val b = layout.boxes.singleOrNull { it.id == id }
            assertNotNull("no box for $id", b)
            assertEquals(id, layout.nodeAt((b!!.left + b.right) / 2, (b.top + b.bottom) / 2))
        }
    }

    fun testSchematicEveryNodeFoundAtItsCentre() {
        assertEveryNodeFindsItself(schematicGraph(), layout("schem"))
    }

    fun testFsmEveryNodeFoundAtItsCentre() {
        assertEveryNodeFindsItself(fsmGraph(), layout("fsm"))
    }

    fun testFsmStartMarkerHasNoBoxAndIsNotInNodeTable() {
        assertTrue(res("fsm.json").contains("rtl_start"))
        assertTrue(layout("fsm").boxes.none { it.id == "rtl_start" })
        assertFalse(fsmGraph().nodes.containsKey("rtl_start"))
    }

    fun testInvisStyleSkippedOthersKept() {
        fun styled(name: String, style: String?) =
            """{"name":"$name",${if (style != null) """"style":"$style",""" else ""}"pos":"10,10","width":"1","height":"1"}"""
        val l = DotLayoutParser.parse(
            jsonOf(styled("hidden", "invis"), styled("filled", "filled"), styled("plain", null)), svgOf("0 0"),
        )!!
        assertEquals(listOf("filled", "plain"), l.boxes.map { it.id })
    }

    fun testInvisNodeWithBadPosDoesNotFailTheGraph() {
        val hidden = """{"name":"hidden","style":"invis","pos":"garbage","width":"1","height":"1"}"""
        val l = DotLayoutParser.parse(jsonOf(hidden, node("n", "10,10", "1", "1")), svgOf("0 0"))!!
        assertEquals(listOf("n"), l.boxes.map { it.id })
    }

    fun testObjectsNotAnArrayIsNull() {
        assertNull(DotLayoutParser.parse("""{"objects":5}""", svgOf("0 0")))
    }

    fun testObjectsNullIsEmptyGraph() {
        val l = DotLayoutParser.parse("""{"objects":null}""", svgOf("0 0"))!!
        assertTrue(l.boxes.isEmpty())
    }

    fun testNonObjectElementIsSkipped() {
        val l = DotLayoutParser.parse("""{"objects":[1,${node("n", "10,10", "1", "1")}]}""", svgOf("0 0"))!!
        assertEquals(listOf("n"), l.boxes.map { it.id })
    }

    fun testNegativeTranslate() {
        // centre (10,20), 36 x 36 pt: x -3.5+10 = 6.5 +-18, y -7-20 = -27 +-18
        val l = DotLayoutParser.parse(jsonOf(node("n", "10,20", "0.5", "0.5")), svgOf("-3.5 -7"))!!
        assertBox(l.boxes[0], 6.5 - 18, -27.0 - 18, 6.5 + 18, -27.0 + 18)
    }

    fun testNegativeViewBoxOrigin() {
        val l = DotLayoutParser.parse(jsonOf(node("n", "1,1", "1", "1")), svgOf("0 0", "-1 -2 100 50"))!!
        assertEquals(100.0, l.width, 0.0)
        assertEquals(50.0, l.height, 0.0)
    }

    fun testControlCharactersInNameStillParse() {
        // dot -Tjson writes raw control characters into strings; Gson's lenient parseString accepts them
        val json = jsonOf(
            node("a\u0001b", "10,10", "1", "1"),
            node("c\u001bd", "50,50", "1", "1"),
        )
        val l = DotLayoutParser.parse(json, svgOf("0 0"))!!
        assertEquals(listOf("a\u0001b", "c\u001bd"), l.boxes.map { it.id })
    }

    fun testAnonymousSubgraphObjectsAreSkippedInRealSchematicJson() {
        assertTrue(res("schem.json").contains("\"name\": \"%1\""))
        val l = layout("schem")
        assertTrue(l.boxes.none { it.id.startsWith("%") })
        assertEquals(schematicGraph().nodes.keys, l.boxes.map { it.id }.toSet())
    }

    /** Box of node [id] straight from the SVG: bounding box of its polygon/ellipse shapes plus the root translate. */
    private fun svgBox(svg: String, id: String, tx: Double, ty: Double): DoubleArray {
        val group = Regex("""<title>${Regex.escape(id)}</title>(.*?)</g>""", RegexOption.DOT_MATCHES_ALL).find(svg)!!.groupValues[1]
        val xs = ArrayList<Double>()
        val ys = ArrayList<Double>()
        Regex("""<polygon[^>]*points="([^"]+)"""").findAll(group).forEach { m ->
            for (pt in m.groupValues[1].trim().split(' ')) {
                val (x, y) = pt.split(',')
                xs += x.toDouble(); ys += y.toDouble()
            }
        }
        Regex("""<ellipse[^>]*cx="([^"]+)" cy="([^"]+)" rx="([^"]+)" ry="([^"]+)"""").findAll(group).forEach { m ->
            val (cx, cy, rx, ry) = m.groupValues.drop(1).map { it.toDouble() }
            xs += cx - rx; xs += cx + rx; ys += cy - ry; ys += cy + ry
        }
        assertTrue("no shape for $id", xs.isNotEmpty())
        return doubleArrayOf(xs.min() + tx, ys.min() + ty, xs.max() + tx, ys.max() + ty)
    }

    private fun assertMatchesSvgShapes(name: String, tx: Double, ty: Double, ids: List<String>) {
        val svg = res("$name.svg")
        val l = layout(name)
        for (id in ids) {
            val e = svgBox(svg, id, tx, ty)
            val b = l.boxes.single { it.id == id }
            // The centre must agree exactly. For record nodes dot's reported width/height can exceed the drawn
            // polygon by about 1pt (n5 in schem: 58.75 vs 57.76), so the size only gets a 1.1pt tolerance.
            assertEquals("$id centre x", (e[0] + e[2]) / 2, (b.left + b.right) / 2, 0.02)
            assertEquals("$id centre y", (e[1] + e[3]) / 2, (b.top + b.bottom) / 2, 0.02)
            assertEquals("$id width", e[2] - e[0], b.right - b.left, 1.1)
            assertEquals("$id height", e[3] - e[1], b.bottom - b.top, 1.1)
        }
    }

    fun testSchematicBoxesMatchSvgShapesWithPad02() {
        // translate(14.4 179.4) is the pad=0.2 graph; hard-coded here so the test does not read it back from the SVG
        assertTrue(res("schem.svg").contains("translate(14.4 179.4)"))
        assertMatchesSvgShapes("schem", 14.4, 179.4, schematicGraph().nodes.keys.toList())
    }

    fun testFsmBoxesMatchSvgShapesWithDefaultPad() {
        assertTrue(res("fsm.svg").contains("translate(4 101.5)"))
        assertMatchesSvgShapes("fsm", 4.0, 101.5, listOf("s0", "s1", "s2"))
    }

    fun testLayoutSizeIsViewBox() {
        val l = layout("schem")
        assertEquals(368.0, l.width, 0.0)
        assertEquals(194.0, l.height, 0.0)
        val f = layout("fsm")
        assertEquals(339.0, f.width, 0.0)
        assertEquals(106.0, f.height, 0.0)
    }

    fun testHandWrittenPad02Translate() {
        // centre (27,86) pt, 0.75 x 0.5 in = 54 x 36 pt -> x 0..54, y(up) 68..104
        val l = DotLayoutParser.parse(jsonOf(node("n0", "27,86", "0.75", "0.5")), svgOf("14.4 51.4"))!!
        assertEquals(1, l.boxes.size)
        assertEquals("n0", l.boxes[0].id)
        assertBox(l.boxes[0], 27 - 27 + 14.4, 51.4 - 86 - 18, 27 + 27 + 14.4, 51.4 - 86 + 18)
        assertBox(l.boxes[0], 14.4, -52.6, 68.4, -16.6)
        assertEquals(100.0, l.width, 0.0)
        assertEquals(50.0, l.height, 0.0)
    }

    fun testHandWrittenDefaultPadTranslate() {
        val l = DotLayoutParser.parse(jsonOf(node("a", "10,20", "1", "1")), svgOf("4 41"))!!
        assertBox(l.boxes[0], 10 - 36 + 4.0, 41.0 - 20 - 36, 10 + 36 + 4.0, 41.0 - 20 + 36)
    }

    fun testYAxisIsFlipped() {
        val l = DotLayoutParser.parse(
            jsonOf(node("lo", "10,10", "0.1", "0.1"), node("hi", "10,30", "0.1", "0.1")), svgOf("0 50"),
        )!!
        // larger y (up) is smaller svg y
        assertTrue(l.boxes.single { it.id == "hi" }.top < l.boxes.single { it.id == "lo" }.top)
    }

    fun testAnonymousSubgraphAndMissingSizeSkipped() {
        val json = jsonOf(
            """{"_gvid":0,"name":"%1","nodes":[0]}""",
            node("n0", "10,10", "1", "1"),
            """{"_gvid":2,"name":"%3","pos":"1,2"}""",
            """{"_gvid":3,"name":"%4","pos":"1,2","width":"1"}""",
        )
        val l = DotLayoutParser.parse(json, svgOf("0 0"))!!
        assertEquals(listOf("n0"), l.boxes.map { it.id })
    }

    fun testNoObjectsKeyIsEmptyGraph() {
        val l = DotLayoutParser.parse("""{"name":"g"}""", svgOf("0 0"))!!
        assertTrue(l.boxes.isEmpty())
        assertNull(l.nodeAt(0.0, 0.0))
    }

    fun testPointOutsideIsNull() {
        val l = DotLayoutParser.parse(jsonOf(node("n", "50,25", "1", "0.5")), svgOf("0 50"))!!
        // box: x 14..86, y 50-25-18=7 .. 43
        assertNull(l.nodeAt(13.9, 25.0))
        assertNull(l.nodeAt(86.1, 25.0))
        assertNull(l.nodeAt(50.0, 6.9))
        assertNull(l.nodeAt(50.0, 43.1))
        assertEquals("n", l.nodeAt(50.0, 25.0))
    }

    fun testBoundaryIsInside() {
        val l = DotLayoutParser.parse(jsonOf(node("n", "50,25", "1", "0.5")), svgOf("0 50"))!!
        assertEquals("n", l.nodeAt(14.0, 25.0))
        assertEquals("n", l.nodeAt(86.0, 25.0))
        assertEquals("n", l.nodeAt(50.0, 7.0))
        assertEquals("n", l.nodeAt(50.0, 43.0))
        assertEquals("n", l.nodeAt(14.0, 7.0))
        assertEquals("n", l.nodeAt(86.0, 43.0))
    }

    fun testOverlapPicksSmallestBox() {
        val l = DotLayout(
            listOf(
                DotNodeBox("big", 0.0, 0.0, 100.0, 100.0),
                DotNodeBox("small", 40.0, 40.0, 60.0, 60.0),
                DotNodeBox("mid", 20.0, 20.0, 80.0, 80.0),
            ),
            100.0, 100.0,
        )
        assertEquals("small", l.nodeAt(50.0, 50.0))
        assertEquals("mid", l.nodeAt(30.0, 30.0))
        assertEquals("big", l.nodeAt(5.0, 5.0))
        // same result whatever the order
        val rev = DotLayout(l.boxes.reversed(), 100.0, 100.0)
        assertEquals("small", rev.nodeAt(50.0, 50.0))
    }

    fun testBadInputsReturnNull() {
        val svg = svgOf("0 0")
        val json = jsonOf(node("n", "1,1", "1", "1"))
        assertNull(DotLayoutParser.parse("", svg))
        assertNull(DotLayoutParser.parse("not json", svg))
        assertNull(DotLayoutParser.parse("[1,2]", svg))
        assertNull(DotLayoutParser.parse(json, ""))
        assertNull(DotLayoutParser.parse(json, svg.replace("translate(0 0)", "")))
        assertNull(DotLayoutParser.parse(json, svg.replace("viewBox", "viewbox")))
        assertNull(DotLayoutParser.parse(json, svgOf("0 0", "0 0 100")))
        assertNull(DotLayoutParser.parse(json, svgOf("0 0", "10 20 30")))
        assertNull(DotLayoutParser.parse(jsonOf(node("n", "5", "1", "1")), svg))
        assertNull(DotLayoutParser.parse(jsonOf(node("n", "1,2,3", "1", "1")), svg))
        assertNull(DotLayoutParser.parse(jsonOf(node("n", "a,b", "1", "1")), svg))
        assertNull(DotLayoutParser.parse(jsonOf(node("n", "1,1", "wide", "1")), svg))
        assertNull(DotLayoutParser.parse(jsonOf(node("n", "1,1", "1", "tall")), svg))
    }

    fun testTranslateOnlyReadFromGraphGroup() {
        // a translate on another element must not be taken
        val svg = """<svg viewBox="0 0 10 10"><g class="node" transform="translate(99 99)"></g>
<g id="graph0" class="graph" transform="scale(1 1) rotate(0) translate(3 7)"></g></svg>"""
        val l = DotLayoutParser.parse(jsonOf(node("n", "0,0", "0", "0")), svg)!!
        assertBox(l.boxes[0], 3.0, 7.0, 3.0, 7.0)
    }
}
