package dev.rtlume.schematic

import junit.framework.TestCase

/** PLAN.md M23-A1: schematic dot generator. Counts below are hand-counted from the fixtures in resources/schematic. */
class SchematicDotTest : TestCase() {

    private data class Edge(val tail: String, val head: String, val attrs: String)

    private val edgeRe = Regex("""^\s+(n\d+(?::p\d+)?) -> (n\d+(?::p\d+)?)(?: \[(.*)])?;$""")

    private fun module(file: String, name: String): YosysModule {
        val text = javaClass.getResource("/schematic/$file.json")!!.readText()
        return (YosysNetlistParser.parse(text) as YosysParseResult.Ok).netlist.module(name)!!
    }

    private fun gen(m: YosysModule, pal: DotPalette = DotPalette.LIGHT): DotGraph =
        (SchematicDot.generate(m, pal) as SchematicResult.Ok).graph

    private fun edges(g: DotGraph): List<Edge> =
        g.text.lines().mapNotNull { edgeRe.matchEntire(it) }.map { Edge(it.groupValues[1], it.groupValues[2], it.groupValues[3]) }

    private fun net(vararg ids: Int): List<YosysBit> = ids.map { YosysBit.Net(it) }

    private fun cell(
        name: String, type: String, dirs: Map<String, String>, conns: Map<String, List<YosysBit>>,
        hide: Boolean = false, src: String? = null,
    ) = YosysCell(name, type, hide, emptyMap(), if (src != null) mapOf("src" to src) else emptyMap(), dirs, conns)

    private fun nn(
        name: String, bits: List<YosysBit>, offset: Int = 0, upto: Boolean = false, hide: Boolean = false, src: String? = null,
    ) = YosysNetname(name, bits, hide, offset, upto, src)

    private fun mod(ports: List<YosysPort>, cells: List<YosysCell>, netnames: List<YosysNetname> = emptyList()) =
        YosysModule("m", emptyMap(), ports, cells, netnames)

    private val inA = mapOf("A" to "input")

    private fun idOf(g: DotGraph, name: String): String = g.nodes.values.single { it.name == name }.id

    fun testTopNodesAndEdges() {
        // top: 7 ports + 3 cells = 10 nodes, no constants.
        // edges: $and A,B (2); u_fsm clk,go,rst (3); u_leaf clk,d (2); outputs y,busy (2) = 9.
        val g = gen(module("top", "top"))
        assertEquals(10, g.nodes.size)
        assertEquals(9, edges(g).size)
    }

    fun testTopAndYDrivesLeafDWithLabelT() {
        val g = gen(module("top", "top"))
        val and = idOf(g, "\$and\$top.sv:20\$4")
        val leaf = idOf(g, "u_leaf")
        // $and layout: A=p0 B=p1 Y=p2; u_leaf layout: clk=p0 d=p1 q=p2
        val e = edges(g).single { it.tail == "$and:p2" && it.head == "$leaf:p1" }
        assertEquals("label=\"t\"", e.attrs)
        // ports feed the and gate with their own names
        val a = idOf(g, "a")
        assertEquals("label=\"a\"", edges(g).single { it.tail == a && it.head == "$and:p0" }.attrs)
        // u_leaf q drives output port y
        val y = idOf(g, "y")
        assertEquals("label=\"y\"", edges(g).single { it.tail == "$leaf:p2" && it.head == y }.attrs)
    }

    fun testFsmModuleWithConstants() {
        // fsm: 4 ports + 7 cells + 6 constant nodes (eq.B, mux13.B, pmux.A, pmux.B low bits, eq_CMP0.B, mux9.B) = 17.
        // edges: eq 2, dff 2, logic_not 1, mux13 3, pmux 5 (A const, B const + nets, S two drivers), eq_CMP0 2, mux9 3, busy 1 = 19.
        val g = gen(module("top", "fsm"))
        assertEquals(17, g.nodes.size)
        assertEquals(19, edges(g).size)
        assertEquals(6, g.nodes.values.count { Regex("""\d+'b[01xz]+""").matches(it.name) })
    }

    fun testConstantNodeLabelAndEdge() {
        val g = gen(module("comb", "comb"))
        // output port k is fed by 4'b10x0 (bits are LSB first in JSON: 0,x,0,1)
        val c = g.nodes.values.single { it.name == "4'b10x0" }
        val k = idOf(g, "k")
        assertTrue(edges(g).any { it.tail == c.id && it.head == k })
        assertTrue(g.text.contains("label=\"4'b10x0\""))
        assertTrue(g.text.contains("fillcolor=\"${DotPalette.LIGHT.constFill}\""))
    }

    fun testCombBusEdges() {
        // comb: 9 ports + 3 cells + 1 constant = 13 nodes.
        // edges: add 2, lt 2, mux 3, outputs sum/pick/lt/pass/k 5 = 12.
        val g = gen(module("comb", "comb"))
        assertEquals(13, g.nodes.size)
        assertEquals(12, edges(g).size)
        val add = idOf(g, "\$add\$comb.sv:3\$1")
        val sum = idOf(g, "sum")
        // one edge per driver, not per bit, and it is thick
        val e = edges(g).single { it.tail == "$add:p2" && it.head == sum }
        assertEquals("label=\"sum[7:0]\", penwidth=2", e.attrs)
        // mux S is a single bit: no penwidth
        val mux = idOf(g, "\$ternary\$comb.sv:4\$2")
        assertEquals("label=\"s\"", edges(g).single { it.head.startsWith("$mux:") && it.tail == idOf(g, "s") }.attrs)
    }

    fun testOutputPortDirectlyFromInputPort() {
        val g = gen(module("comb", "comb"))
        val e = edges(g).single { it.tail == idOf(g, "n") && it.head == idOf(g, "pass") }
        assertEquals("label=\"n[3:0]\", penwidth=2", e.attrs)
    }

    fun testSequentialCells() {
        // seq: 5 ports + 2 cells = 7 nodes. edges: adff ARST,CLK,D (3); dff CLK,D (2); outputs q,qa (2) = 7.
        val g = gen(module("seq", "seq"))
        assertEquals(7, g.nodes.size)
        assertEquals(7, edges(g).size)
        val adff = g.nodes.values.single { it.type == "\$adff" }
        // adff layout: ARST=p0 CLK=p1 D=p2 Q=p3
        val rst = idOf(g, "rst_n")
        assertEquals("label=\"rst_n\"", edges(g).single { it.tail == rst && it.head == "${adff.id}:p0" }.attrs)
        assertTrue(g.text.contains("{{<p0>ARST|<p1>CLK|<p2>D}|\$adff|{<p3>Q}}"))
    }

    fun testParamodTitleAndInstanceStyle() {
        // ptop: 2 ports + 1 cell = 3 nodes, edges x->u_p.i and u_p.o->y.
        val g = gen(module("param", "ptop"))
        assertEquals(3, g.nodes.size)
        assertEquals(2, edges(g).size)
        assertTrue(g.text.contains("u_p\\npleaf\\ (W=4)"))
        val line = g.text.lines().single { it.contains("rtl_name=\"u_p\"") }
        assertTrue(line, line.contains("style=\"rounded,filled\""))
        val internal = gen(module("comb", "comb")).text.lines().first { it.contains("shape=record") }
        assertTrue(internal, internal.contains("style=filled,"))
    }

    fun testInternalCellShowsOnlyType() {
        val g = gen(module("top", "top"))
        assertTrue(g.text.contains("{{<p0>A|<p1>B}|\$and|{<p2>Y}}"))
        assertTrue(g.text.contains("|u_leaf\\nleaf|") || g.text.contains("|u_leaf\\nleaf\\"))
    }

    fun testPrettyType() {
        assertEquals("pleaf (W=4)", SchematicDot.prettyType("\$paramod\\pleaf\\W=s32'00000000000000000000000000000100"))
        assertEquals("leaf (W=4, D=2)", SchematicDot.prettyType("\$paramod\\leaf\\W=4\\D=2"))
        assertEquals("leaf (W=-1)", SchematicDot.prettyType("\$paramod\\leaf\\W=s4'1111"))
        assertEquals("leaf", SchematicDot.prettyType("\$paramod\$0123abcd\\leaf"))
        assertEquals("leaf", SchematicDot.prettyType("\\leaf"))
        assertEquals("\$and", SchematicDot.prettyType("\$and"))
    }

    fun testRtlSrcMatchesModel() {
        val m = module("top", "top")
        val g = gen(m)
        for (c in m.cells) {
            val info = g.nodes.getValue(idOf(g, c.name))
            assertEquals(c.src, info.src)
            assertNotNull(c.src)
            assertTrue(g.text.contains("rtl_name=\"${c.name}\", rtl_src=\"${c.src}\""))
        }
        // a module port takes the src of its netname
        val clk = g.nodes.getValue(idOf(g, "clk"))
        assertEquals(m.netnames.single { it.name == "clk" }.src, clk.src)
        assertTrue(clk.src != null)
    }

    fun testNoSrcMeansNoRtlSrc() {
        val m = YosysModule(
            "m", emptyMap(),
            listOf(YosysPort("i", "input", listOf(YosysBit.Net(1)))),
            listOf(YosysCell("\$c", "\$not", true, emptyMap(), emptyMap(), mapOf("A" to "input"), mapOf("A" to listOf(YosysBit.Net(1))))),
            emptyList(),
        )
        val g = gen(m)
        assertFalse(g.text.contains("rtl_src"))
        assertNull(g.nodes.values.first { it.name == "\$c" }.src)
        assertTrue(g.text.contains("rtl_name=\"\$c\""))
    }

    fun testDotTextEscaping() {
        val weird = "we\\ird \"n{a}|m<x> \$y"
        val m = YosysModule(
            "mo\"d", emptyMap(),
            listOf(YosysPort(weird, "input", listOf(YosysBit.Net(1)))),
            listOf(
                YosysCell(
                    weird, "ty\\pe", false, emptyMap(), mapOf("src" to "a\"b.sv:1.1-1.2"),
                    mapOf(weird to "input"), mapOf(weird to listOf(YosysBit.Net(1))),
                ),
            ),
            emptyList(),
        )
        val g = gen(m)
        // record label: backslash, quote, braces, bar, angle brackets and space escaped; '$' untouched
        assertTrue(g.text, g.text.contains("<p0>we\\\\ird\\ \\\"n\\{a\\}\\|m\\<x\\>\\ \$y"))
        assertTrue(g.text.contains("we\\\\ird\\ \\\"n\\{a\\}\\|m\\<x\\>\\ \$y\\nty\\\\pe"))
        // plain quoted attributes
        assertTrue(g.text.contains("rtl_name=\"we\\\\ird \\\"n{a}|m<x> \$y\""))
        assertTrue(g.text.contains("rtl_src=\"a\\\"b.sv:1.1-1.2\""))
        assertTrue(g.text.contains("digraph \"mo\\\"d\" {"))
        assertTrue(g.text.contains("label=\"we\\\\ird \\\"n{a}|m<x> \$y\""))
    }

    fun testUndrivenAndInoutDoNotCrashOrDrawEdges() {
        val m = YosysModule(
            "m", emptyMap(),
            listOf(
                YosysPort("io", "inout", listOf(YosysBit.Net(1))),
                YosysPort("o", "output", listOf(YosysBit.Net(2), YosysBit.Const('z'))),
            ),
            listOf(YosysCell("c", "\$not", false, emptyMap(), emptyMap(), mapOf("A" to "input", "Y" to "output"),
                mapOf("A" to listOf(YosysBit.Net(7)), "Y" to listOf(YosysBit.Net(2))))),
            emptyList(),
        )
        val g = gen(m)
        val es = edges(g)
        // A is driven by nothing (net 7): no edge. Output o gets c.Y (net 2) and a const z node.
        assertEquals(2, es.size)
        assertFalse(es.any { it.tail == it.head })
        assertTrue(g.nodes.values.any { it.name == "1'bz" })
    }

    fun testPaletteIsApplied() {
        val m = module("comb", "comb")
        val dark = gen(m, DotPalette.DARK).text
        val light = gen(m, DotPalette.LIGHT).text
        val d = DotPalette.DARK
        val l = DotPalette.LIGHT
        for (c in listOf(d.background, d.foreground, d.edge, d.nodeFill, d.nodeBorder, d.portFill, d.constFill)) {
            assertTrue("dark text lacks $c", dark.contains(c))
        }
        for (c in listOf(l.background, l.foreground, l.edge, l.nodeFill, l.nodeBorder, l.portFill, l.constFill, l.accent)) {
            assertFalse("dark text still has $c", dark.contains(c))
        }
        for (c in listOf(d.background, d.foreground, d.edge, d.nodeFill, d.nodeBorder, d.portFill, d.constFill)) {
            assertFalse("light text has dark colour $c", light.contains(c))
        }
    }

    fun testGraphHeaderAndRanks() {
        val t = gen(module("top", "top")).text
        assertTrue(t.contains("rankdir=LR"))
        assertTrue(t.contains("fontname=\"Helvetica\", fontsize=10"))
        // inputs a,b,clk,go,rst are n0..: top declares clk,rst,go,a,b,y,busy -> inputs n0-n4, outputs n5-n6
        assertTrue(t, t.contains("{ rank=source; n0; n1; n2; n3; n4; }"))
        assertTrue(t, t.contains("{ rank=sink; n5; n6; }"))
    }

    fun testTooLarge() {
        val fsm = module("top", "fsm")
        assertEquals(SchematicResult.TooLarge(7), SchematicDot.generate(fsm, DotPalette.LIGHT, maxCells = 6))
        assertTrue(SchematicDot.generate(fsm, DotPalette.LIGHT, maxCells = 7) is SchematicResult.Ok)
        assertTrue(SchematicDot.generate(fsm, DotPalette.LIGHT) is SchematicResult.Ok)
        // the default limit is 1000 cells
        assertEquals(1000, SchematicDot.DEFAULT_MAX_CELLS)
        fun many(n: Int) = mod(emptyList(), (0 until n).map { cell("c$it", "\$not", mapOf("A" to "input"), mapOf("A" to net(it))) })
        assertTrue(SchematicDot.generate(many(1000), DotPalette.LIGHT) is SchematicResult.Ok)
        assertEquals(SchematicResult.TooLarge(1001), SchematicDot.generate(many(1001), DotPalette.LIGHT))
    }

    // ---- port naming rule: port name, then fewest bits, then JSON order ----

    fun testNamingPrefersPortNameOverNarrowerAlias() {
        // alias.sv: wire [2:0] sl = a[2:0]; ~sl reads a[2:0] -> label a[2:0], not sl[...]
        val g = gen(module("alias", "al"))
        val a = idOf(g, "a")
        val e = edges(g).single { it.tail == a && it.attrs.startsWith("label=\"a[2:0]\"") }
        assertEquals("label=\"a[2:0]\", penwidth=2", e.attrs)
        assertTrue(edges(g).none { it.attrs.contains("sl") })
    }

    fun testNamingFewestBitsAmongNonPortAliases() {
        val m = mod(
            emptyList(),
            listOf(
                cell("x", "\$not", mapOf("Q" to "output"), mapOf("Q" to net(1, 2, 3, 4))),
                cell("y", "\$not", inA, mapOf("A" to net(1, 2))),
            ),
            listOf(nn("wide", net(1, 2, 3, 4)), nn("narrow", net(1, 2))),
        )
        val g = gen(m)
        assertEquals("label=\"narrow[1:0]\", penwidth=2", edges(g).single().attrs)
    }

    fun testNamingTieTakesFirstInJsonOrderAndSkipsHidden() {
        val m = mod(
            emptyList(),
            listOf(
                cell("x", "\$not", mapOf("Q" to "output"), mapOf("Q" to net(1, 2))),
                cell("y", "\$not", inA, mapOf("A" to net(1, 2))),
            ),
            listOf(nn("\$hid", net(1, 2), hide = true), nn("aa", net(1, 2)), nn("bb", net(1, 2))),
        )
        assertEquals("label=\"aa[1:0]\", penwidth=2", edges(gen(m)).single().attrs)
    }

    // ---- port labels and edge index ranges ----

    fun testPortLabelsUseOffsetAndUpto() {
        val g = gen(module("alias", "al"))
        fun portLine(n: String) = g.text.lines().single { it.contains("rtl_name=\"$n\"") }
        assertTrue(portLine("hi"), portLine("hi").contains("label=\"hi[7:4]\""))
        assertTrue(portLine("up"), portLine("up").contains("label=\"up[0:3]\""))
        assertTrue(portLine("a"), portLine("a").contains("label=\"a[7:0]\""))
        val hi = idOf(g, "hi")
        assertTrue(edges(g).any { it.tail == hi && it.attrs == "label=\"hi[7:4]\", penwidth=2" })
        val up = idOf(g, "up")
        assertTrue(edges(g).any { it.tail == up && it.attrs == "label=\"up[0:3]\", penwidth=2" })
    }

    fun testPortLabelWithoutNetnameAndSingleBit() {
        val m = mod(
            listOf(
                YosysPort("nonn", "input", net(1, 2, 3)),
                YosysPort("one", "input", net(4)),
                YosysPort("u", "input", net(11, 12, 13, 14)),
            ),
            emptyList(),
            listOf(nn("one", net(4), offset = 5), nn("u", net(11, 12, 13, 14), offset = 2, upto = true)),
        )
        val t = gen(m).text
        assertTrue(t, t.contains("label=\"nonn[2:0]\""))
        assertTrue(t, t.contains("label=\"one\""))
        assertTrue(t, t.contains("label=\"u[2:5]\""))
    }

    fun testEdgeLabelSingleBitRangeAndNonContiguous() {
        val m = mod(
            listOf(YosysPort("bus", "input", net(1, 2, 3, 4)), YosysPort("one", "input", net(9)), YosysPort("u", "input", net(11, 12, 13, 14))),
            listOf(
                cell("c", "\$x", mapOf("A" to "input", "B" to "input", "C" to "input", "D" to "input", "E" to "input"),
                    mapOf("A" to net(2), "B" to net(2, 3), "C" to net(4, 2), "D" to net(12), "E" to net(9))),
            ),
            listOf(nn("bus", net(1, 2, 3, 4)), nn("one", net(9), offset = 5), nn("u", net(11, 12, 13, 14), offset = 2, upto = true)),
        )
        val g = gen(m)
        val c = idOf(g, "c")
        fun attrsAt(p: String) = edges(g).single { it.head == "$c:$p" }.attrs
        assertEquals("label=\"bus[1]\"", attrsAt("p0"))
        assertEquals("label=\"bus[2:1]\", penwidth=2", attrsAt("p1"))
        assertEquals("label=\"bus[...]\", penwidth=2", attrsAt("p2"))
        assertEquals("label=\"u[4]\"", attrsAt("p3"))
        assertEquals("label=\"one\"", attrsAt("p4"))
    }

    // ---- driver priority ----

    private fun sinkOnNet1(vararg drivers: YosysCell) = cell("z", "\$not", inA, mapOf("A" to net(1))).let { z ->
        listOf(*drivers, z)
    }

    fun testInoutPortDrives() {
        val m = mod(listOf(YosysPort("io", "inout", net(1))), listOf(cell("z", "\$not", inA, mapOf("A" to net(1)))))
        val g = gen(m)
        assertEquals(1, edges(g).size)
        assertTrue(edges(g).single().let { it.tail == idOf(g, "io") && it.head == "${idOf(g, "z")}:p0" })
    }

    fun testPortBeatsCellDriver() {
        val m = mod(
            listOf(YosysPort("i", "input", net(1))),
            sinkOnNet1(cell("x", "\$not", mapOf("Y" to "output"), mapOf("Y" to net(1)))),
        )
        val g = gen(m)
        val e = edges(g).single()
        assertEquals(idOf(g, "i"), e.tail)
    }

    fun testFirstPortWinsAmongPorts() {
        val m = mod(
            listOf(YosysPort("i1", "input", net(1)), YosysPort("i2", "input", net(1))),
            listOf(cell("z", "\$not", inA, mapOf("A" to net(1)))),
        )
        val g = gen(m)
        assertEquals(idOf(g, "i1"), edges(g).single().tail)
    }

    fun testFirstCellWinsAmongCells() {
        val m = mod(
            emptyList(),
            sinkOnNet1(
                cell("x1", "\$not", mapOf("Y" to "output"), mapOf("Y" to net(1))),
                cell("x2", "\$not", mapOf("Y" to "output"), mapOf("Y" to net(1))),
            ),
        )
        val g = gen(m)
        assertEquals("${idOf(g, "x1")}:p0", edges(g).single().tail)
    }

    // ---- unknown pin directions (cell type yosys could not resolve) ----

    fun testCellWithoutPortDirections() {
        val result = SchematicDot.generate(module("mystery", "t2"), DotPalette.LIGHT) as SchematicResult.Ok
        val g = result.graph
        assertEquals(listOf("m0 (mystery): port directions unknown"), result.notes)
        val m0 = idOf(g, "m0")
        assertTrue(g.text, g.text.contains("{{<p0>i?|<p1>o?}|m0\\nmystery}"))
        val es = edges(g)
        // a -> m0.i (sink of unknown pin), m0.o -> y and z (fallback driver); no self loop
        assertEquals(es.toString(), 3, es.size)
        assertEquals("label=\"a\", style=dashed", es.single { it.tail == idOf(g, "a") && it.head == "$m0:p0" }.attrs)
        assertEquals("label=\"y\", style=dashed", es.single { it.tail == "$m0:p1" && it.head == idOf(g, "y") }.attrs)
        assertEquals("label=\"y\", style=dashed", es.single { it.tail == "$m0:p1" && it.head == idOf(g, "z") }.attrs)
    }

    fun testKnownCellsHaveNoNotesAndSolidEdges() {
        val r = SchematicDot.generate(module("top", "top"), DotPalette.LIGHT) as SchematicResult.Ok
        assertEquals(emptyList<String>(), r.notes)
        assertFalse(r.graph.text.contains("dashed"))
        assertFalse(r.graph.text.contains("?"))
    }

    fun testPartialDirectionsKnownDriverBeatsUnknownPin() {
        // c: A input (known), Q unknown; e: U unknown reading a net a port drives; d: B reads c.Q
        val m = mod(
            listOf(YosysPort("in", "input", net(1))),
            listOf(
                cell("c", "\$x", mapOf("A" to "input"), mapOf("A" to net(1), "Q" to net(2))),
                cell("e", "\$x", emptyMap(), mapOf("U" to net(1))),
                cell("d", "\$x", mapOf("B" to "input"), mapOf("B" to net(2))),
            ),
        )
        val r = SchematicDot.generate(m, DotPalette.LIGHT) as SchematicResult.Ok
        val g = r.graph
        assertEquals(listOf("c (\$x): port directions unknown", "e (\$x): port directions unknown"), r.notes)
        val es = edges(g)
        val c = idOf(g, "c")
        val e = idOf(g, "e")
        val inn = idOf(g, "in")
        assertEquals("", es.single { it.tail == inn && it.head == "$c:p0" }.attrs)
        assertEquals("style=dashed", es.single { it.tail == inn && it.head == "$e:p0" }.attrs)
        assertEquals("style=dashed", es.single { it.tail == "$c:p1" && it.head == "${idOf(g, "d")}:p0" }.attrs)
        assertEquals(3, es.size)
    }

    fun testInstanceInoutPinIsFallbackDriver() {
        val r = SchematicDot.generate(module("inout", "t4"), DotPalette.LIGHT) as SchematicResult.Ok
        val g = r.graph
        assertEquals(listOf("p0 (pad): inout pins may be drawn as drivers"), r.notes)
        val p0 = idOf(g, "p0")
        val not = g.nodes.values.single { it.type == "\$not" }.id
        val es = edges(g)
        // pad pins in JSON order: d=p0, io=p1, oe=p2; the arrow stays because the sink pin is a known input
        val e = es.single { it.head == "$not:p0" }
        assertEquals("$p0:p1", e.tail)
        assertTrue(e.attrs, e.attrs.contains("style=dashed"))
        assertFalse(e.attrs, e.attrs.contains("dir=none"))
        assertTrue(es.none { it.tail == "$p0:p1" && it.head == "$p0:p1" })
    }

    fun testInoutAndUnknownNotesBothListed() {
        val m = mod(
            emptyList(),
            listOf(cell("u", "leaf", mapOf("a" to "inout"), mapOf("a" to net(1), "b" to net(2)))),
        )
        val r = SchematicDot.generate(m, DotPalette.LIGHT) as SchematicResult.Ok
        assertEquals(listOf("u (leaf): port directions unknown", "u (leaf): inout pins may be drawn as drivers"), r.notes)
    }

    fun testInoutPinDoesNotDriveWhenModuleInputDrivesNet() {
        val m = mod(
            listOf(YosysPort("a", "input", net(1))),
            listOf(cell("p", "pad", mapOf("io" to "inout"), mapOf("io" to net(1)))),
        )
        val g = gen(m)
        val es = edges(g)
        val e = es.single { it.tail == idOf(g, "a") && it.head == "${idOf(g, "p")}:p0" }
        assertFalse(e.attrs, e.attrs.contains("style=dashed"))
        assertEquals(1, es.size)
    }

    fun testInoutDriverIntoUnknownPinKeepsArrow() {
        val m = mod(
            emptyList(),
            listOf(
                cell("p", "pad", mapOf("io" to "inout"), mapOf("io" to net(1))),
                cell("u", "mystery", emptyMap(), mapOf("U" to net(1))),
            ),
        )
        val g = gen(m)
        val e = edges(g).single { it.tail == "${idOf(g, "p")}:p0" && it.head == "${idOf(g, "u")}:p0" }
        assertTrue(e.attrs, e.attrs.contains("style=dashed"))
        assertFalse(e.attrs, e.attrs.contains("dir=none"))
    }

    fun testTwoUnknownPinsHaveNoArrow() {
        val g = gen(module("chain", "t3"))
        val es = edges(g)
        val zsrc = idOf(g, "zsrc")
        val alast = idOf(g, "alast")
        // all pins are unknown and sit in the left column (i=p0, o=p1); the first cell in JSON order (alast) wins the net
        val between = es.single { it.tail.startsWith("$alast:") && it.head.startsWith("$zsrc:") }
        assertTrue(between.attrs, between.attrs.contains("dir=none"))
        assertTrue(between.attrs, between.attrs.contains("style=dashed"))
        val fromPort = es.single { it.tail == idOf(g, "a") && it.head == "$zsrc:p0" }
        assertFalse(fromPort.attrs, fromPort.attrs.contains("dir=none"))
    }

    fun testUnknownPinTiedToItsOwnCellHasNoSelfEdge() {
        val g = gen(module("fb", "fb"))
        val m3 = idOf(g, "m3")
        assertTrue(edges(g).toString(), edges(g).none { it.tail.startsWith("$m3:") || it.head.startsWith("$m3:") })
    }

    fun testRealFeedbackLoopIsDrawn() {
        val g = gen(module("loop", "lp"))
        val mux = g.nodes.values.single { it.type == "\$mux" }.id
        // Y fed back into its own A: a known output, so the self edge stays
        val loop = edges(g).filter { it.tail.startsWith("$mux:") && it.head.startsWith("$mux:") }
        assertEquals(loop.toString(), 1, loop.size)
        assertEquals("$mux:p3", loop.single().tail)
        assertEquals("$mux:p0", loop.single().head)
        assertFalse(loop.single().attrs.contains("dashed"))
    }

    fun testKnownOutputBeatsUnknownPinOnSameNet() {
        val g = gen(module("fb", "fb"))
        val and = g.nodes.values.single { it.type == "\$and" }.id
        val m1 = idOf(g, "m1")
        val es = edges(g)
        // $and Y (p2) -> m1.i (p0), dashed because the sink pin is unknown
        val e = es.single { it.head == "$m1:p0" }
        assertEquals("$and:p2", e.tail)
        assertTrue(e.attrs, e.attrs.contains("style=dashed"))
        assertTrue(es.none { it.tail.startsWith("$m1:") })
    }

    fun testConstantIntoUnknownPinIsDashed() {
        val g = gen(module("fb", "fb"))
        val m2 = idOf(g, "m2")
        val const = g.nodes.values.single { it.kind == DotNodeKind.CONST && it.name == "1'b1" }.id
        val e = edges(g).single { it.head == "$m2:p0" }
        assertEquals(const, e.tail)
        assertTrue(e.attrs, e.attrs.contains("style=dashed"))
    }

    // ---- node kinds ----

    fun testNodeKinds() {
        val top = gen(module("top", "top")).nodes.values
        top.single { it.name == "clk" }.let { assertEquals(DotNodeKind.PORT, it.kind); assertNull(it.type) }
        top.single { it.name == "\$and\$top.sv:20\$4" }.let { assertEquals(DotNodeKind.CELL, it.kind); assertEquals("\$and", it.type) }
        top.single { it.name == "u_leaf" }.let { assertEquals(DotNodeKind.INSTANCE, it.kind); assertEquals("leaf", it.type) }
        val param = gen(module("param", "ptop")).nodes.values
        param.single { it.name == "u_p" }.let {
            assertEquals(DotNodeKind.INSTANCE, it.kind)
            assertEquals("\$paramod\\pleaf\\W=s32'00000000000000000000000000000100", it.type)
        }
        gen(module("comb", "comb")).nodes.values.single { it.name == "4'b10x0" }.let {
            assertEquals(DotNodeKind.CONST, it.kind)
            assertNull(it.type)
        }
    }

    fun testPlainInstanceStyle() {
        val m = mod(emptyList(), listOf(cell("u", "leaf", emptyMap(), emptyMap())))
        val g = gen(m)
        val line = g.text.lines().single { it.contains("rtl_name=\"u\"") }
        assertTrue(line, line.contains("style=\"rounded,filled\""))
        assertEquals(DotNodeKind.INSTANCE, g.nodes.getValue(idOf(g, "u")).kind)
    }

    // ---- constants ----

    fun testConstantNodeCarriesSinkSrcAndEdgePenwidth() {
        val m = mod(
            emptyList(),
            listOf(cell("c", "\$x", mapOf("A" to "input", "B" to "input"),
                mapOf("A" to listOf(YosysBit.Const('1'), YosysBit.Const('0')), "B" to listOf(YosysBit.Const('1'))), src = "f.sv:1.1-1.5")),
        )
        val g = gen(m)
        val consts = g.nodes.values.filter { it.kind == DotNodeKind.CONST }
        assertEquals(2, consts.size)
        for (c in consts) {
            assertEquals("f.sv:1.1-1.5", c.src)
            assertTrue(g.text, g.text.contains("rtl_name=\"${c.name}\", rtl_src=\"f.sv:1.1-1.5\""))
        }
        val c = idOf(g, "c")
        assertEquals("penwidth=2", edges(g).single { it.head == "$c:p0" }.attrs)
        assertEquals("", edges(g).single { it.head == "$c:p1" }.attrs)
    }

    // ---- colours bound to the right attributes ----

    fun testPaletteBoundToAttributes() {
        val p = DotPalette.DARK
        val g = gen(module("comb", "comb"), p).text
        fun line(prefix: String) = g.lines().single { it.startsWith(prefix) }
        assertTrue(line("  graph ["), line("  graph [").contains("bgcolor=\"${p.background}\""))
        val node = line("  node [")
        assertTrue(node, node.contains("color=\"${p.nodeBorder}\", fontcolor=\"${p.foreground}\""))
        assertTrue(node, node.contains("fillcolor=\"${p.nodeFill}\""))
        val edge = line("  edge [")
        assertTrue(edge, edge.contains("color=\"${p.edge}\", fontcolor=\"${p.foreground}\""))
        val sumLines = g.lines().filter { it.contains("rtl_name=\"sum\"") }
        assertTrue(sumLines.isNotEmpty())
        assertTrue(sumLines.all { it.contains("fillcolor=\"${p.portFill}\"") })
        assertTrue(g.lines().single { it.contains("rtl_name=\"4'b10x0\"") }.contains("fillcolor=\"${p.constFill}\""))
    }

    fun testPrettyTypeAbsurdWidthShowsTextAsIs() {
        assertEquals("leaf (W=s99999999999'1)", SchematicDot.prettyType("\$paramod\\leaf\\W=s99999999999'1"))
        assertEquals("leaf (W=99999999999)", SchematicDot.prettyType("\$paramod\\leaf\\W=99999999999"))
    }

    fun testOutputIsStable() {
        for ((f, mn) in listOf("top" to "top", "top" to "fsm", "comb" to "comb", "seq" to "seq", "param" to "ptop")) {
            val a = gen(module(f, mn))
            val b = gen(module(f, mn))
            assertEquals(a.text, b.text)
            assertEquals(a.nodes, b.nodes)
        }
    }
}
