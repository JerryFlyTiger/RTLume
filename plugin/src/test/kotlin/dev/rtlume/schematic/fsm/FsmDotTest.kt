package dev.rtlume.schematic.fsm

import com.google.gson.JsonParser
import dev.rtlume.schematic.DotNodeKind
import dev.rtlume.schematic.DotPalette
import junit.framework.TestCase

/** PLAN.md M23-A2: FSM state diagram dot text. */
class FsmDotTest : TestCase() {

    private fun machine(fixture: String): List<FsmMachine> {
        val text = checkNotNull(javaClass.getResourceAsStream("/schematic/fsm/$fixture.json")).bufferedReader().use { it.readText() }
        val modules = JsonParser.parseString(text).asJsonObject.getAsJsonObject("modules")
        return modules.entrySet().flatMap { YosysFsmDecoder.decode(it.value.asJsonObject) }
            .map { (it as FsmDecodeResult.Ok).machine }
    }

    private fun edges(dot: String): List<String> = dot.lines().filter { it.contains(" -> ") }

    private val enumDot get() = FsmDot.generate(machine("enum_fsm").single(), DotPalette.LIGHT)

    fun testEdgesAreMergedPerStatePair() {
        val dot = enumDot.text
        // reset arrow + 5 distinct (from, to) pairs from 7 rows.
        assertEquals(6, edges(dot).size)
        assertTrue(dot, dot.contains("s0 -> s0 [label=\"!rst & !go\\nrst\"];"))
        assertTrue(dot, dot.contains("s0 -> s2 [label=\"!rst & go\"];"))
        assertTrue(dot, dot.contains("s1 -> s0 [label=\"\"];"))
        assertTrue(dot, dot.contains("s2 -> s1 [label=\"!rst\"];"))
        assertTrue(dot, dot.contains("s2 -> s0 [label=\"rst\"];"))
    }

    fun testAllDontCareConditionIsEmptyLabel() {
        val m = FsmMachine(
            "c", "n", null,
            listOf(FsmState(0, "0", "A", true), FsmState(1, "1", "B", false)),
            listOf(FsmTransition(0, 1, "--")),
            listOf("x", "y"), null,
        )
        assertTrue(FsmDot.generate(m, DotPalette.LIGHT).text.contains("s0 -> s1 [label=\"\"];"))
    }

    fun testResetStyleAndStartArrow() {
        val dot = enumDot.text
        val s0 = dot.lines().single { it.trimStart().startsWith("s0 [") }
        assertTrue(s0, s0.contains("peripheries=2"))
        assertTrue(s0, s0.contains("color=\"#1f6feb\""))
        for (id in listOf("s1", "s2")) {
            val l = dot.lines().single { it.trimStart().startsWith("$id [") }
            assertFalse(l, l.contains("peripheries"))
            assertFalse(l, l.contains("#1f6feb"))
        }
        assertTrue(dot, dot.contains("rtl_start [shape=point"))
        assertEquals(1, Regex("peripheries=2").findAll(dot).count())
        // enum_fsm's reset is a guess (no async reset), so the start arrow is dashed; accent colour.
        assertTrue(dot, dot.contains("  rtl_start -> s0 [color=\"#1f6feb\", style=dashed];\n"))
        val dark = FsmDot.generate(machine("enum_fsm").single(), DotPalette.DARK).text
        assertTrue(dark, dark.contains("  rtl_start -> s0 [color=\"#58a6ff\", style=dashed];\n"))
    }

    private fun threeStates(resetIndex: Int?, guessed: Boolean = false, src: String? = null) = FsmMachine(
        "c", "n", src,
        listOf("A", "B", "C").mapIndexed { i, n -> FsmState(i, "$i", n, i == resetIndex) },
        listOf(FsmTransition(0, 1, "1")), listOf("x"), null, null, guessed,
    )

    fun testStartArrowPointsAtTheRealResetState() {
        val dot = FsmDot.generate(threeStates(1), DotPalette.LIGHT).text
        assertTrue(dot, dot.contains("  rtl_start -> s1 [color=\"#1f6feb\"];\n"))
        assertFalse(dot, dot.contains("rtl_start -> s0"))
        assertFalse(dot, dot.contains("rtl_start -> s2"))
        assertEquals(1, Regex("peripheries=2").findAll(dot).count())
        assertTrue(dot, dot.lines().single { it.trimStart().startsWith("s1 [") }.contains("peripheries=2"))
        assertFalse(dot, dot.lines().single { it.trimStart().startsWith("s0 [") }.contains("peripheries"))
        assertFalse(dot, dot.contains("dashed"))
    }

    fun testResetStateFromSyncdoneFixture() {
        val dot = FsmDot.generate(machine("syncdone_fsm").single(), DotPalette.LIGHT).text
        assertTrue(dot, dot.contains("rtl_start -> s1 ["))
        assertTrue(dot, dot.lines().single { it.trimStart().startsWith("s1 [") }.contains("peripheries=2"))
        assertEquals(1, Regex("peripheries=2").findAll(dot).count())
    }

    fun testGuessedResetIsDashed() {
        val guessed = FsmDot.generate(threeStates(2, guessed = true), DotPalette.LIGHT).text
        assertTrue(guessed, guessed.contains("  rtl_start -> s2 [color=\"#1f6feb\", style=dashed];\n"))
        val arst = FsmDot.generate(machine("arst_fsm").single(), DotPalette.LIGHT).text
        assertFalse(arst, arst.contains("dashed"))
    }

    fun testNoResetMeansNoStartNodeAndArrow() {
        val g = FsmDot.generate(threeStates(null), DotPalette.LIGHT)
        assertFalse(g.text, g.text.contains("rtl_start"))
        assertFalse(g.text, g.text.contains("peripheries"))
        assertEquals(setOf("s0", "s1", "s2"), g.nodes.keys)
        assertEquals(1, edges(g.text).size)
    }

    private fun wide(width: Int, vararg rows: String) = FsmMachine(
        "c", "n", null,
        listOf(FsmState(0, "0", "A", true), FsmState(1, "1", "B", false)),
        rows.map { FsmTransition(0, 1, it) }, List(width) { "i$it" }, null,
    )

    fun testRowsCoveringEveryInputCombinationGiveEmptyLabel() {
        val pad = "-".repeat(11)
        val dot = FsmDot.generate(wide(12, "0$pad", "1$pad"), DotPalette.LIGHT).text
        assertTrue(dot, dot.contains("s0 -> s1 [label=\"\"];"))
        // Partial cover keeps the conditions.
        val partial = FsmDot.generate(wide(12, "00" + "-".repeat(10), "11" + "-".repeat(10)), DotPalette.LIGHT).text
        assertTrue(partial, partial.contains("s0 -> s1 [label=\"!i0 & !i1\\ni0 & i1\"];"))
        // Two inputs: the union of four minterms is everything; three of them are not.
        assertTrue(FsmDot.generate(wide(2, "00", "01", "10", "11"), DotPalette.LIGHT).text.contains("s0 -> s1 [label=\"\"];"))
        assertFalse(FsmDot.generate(wide(2, "00", "01", "10"), DotPalette.LIGHT).text.contains("s0 -> s1 [label=\"\"]"))
        // Value 0 is the only one missing: the label stays (a `0 until` -> `1 until` slip would drop it).
        assertFalse(FsmDot.generate(wide(2, "01", "10", "11"), DotPalette.LIGHT).text.contains("s0 -> s1 [label=\"\"]"))
        // Rows of different widths are never judged to cover everything.
        val mixed = FsmDot.generate(wide(2, "1", "0-"), DotPalette.LIGHT).text
        assertFalse(mixed, mixed.contains("s0 -> s1 [label=\"\"]"))
        // Overlapping rows that together cover everything.
        assertTrue(FsmDot.generate(wide(2, "1-", "-1", "00"), DotPalette.LIGHT).text.contains("s0 -> s1 [label=\"\"];"))
    }

    fun testWideInputsAreNotCheckedForCoverage() {
        val pad = "-".repeat(12)
        val dot = FsmDot.generate(wide(13, "0$pad", "1$pad"), DotPalette.LIGHT).text
        assertTrue(dot, dot.contains("s0 -> s1 [label=\"!i0\\ni0\"];"))
    }

    fun testGraphAttributesAndPalette() {
        val light = enumDot.text
        val lines = light.lines()
        assertEquals("digraph fsm {", lines.first())
        assertTrue(light, lines.contains("  graph [rankdir=LR, bgcolor=\"#ffffff\", fontname=\"Helvetica\", fontsize=10];"))
        assertTrue(
            light,
            lines.contains(
                "  node [shape=ellipse, style=filled, fillcolor=\"#f2f4f7\", color=\"#6b7280\", " +
                    "fontcolor=\"#1f1f1f\", fontname=\"Helvetica\", fontsize=10];",
            ),
        )
        assertTrue(light, lines.contains("  edge [color=\"#4a4a4a\", fontcolor=\"#1f1f1f\", fontname=\"Helvetica\", fontsize=10];"))
        val dark = FsmDot.generate(machine("enum_fsm").single(), DotPalette.DARK).text
        val dl = dark.lines()
        assertTrue(dark, dl.contains("  graph [rankdir=LR, bgcolor=\"#1e1f22\", fontname=\"Helvetica\", fontsize=10];"))
        assertTrue(
            dark,
            dl.contains(
                "  node [shape=ellipse, style=filled, fillcolor=\"#2b2d30\", color=\"#8c9099\", " +
                    "fontcolor=\"#dfe1e5\", fontname=\"Helvetica\", fontsize=10];",
            ),
        )
        assertTrue(dark, dl.contains("  edge [color=\"#a8adb5\", fontcolor=\"#dfe1e5\", fontname=\"Helvetica\", fontsize=10];"))
        assertTrue(dark, dark.contains("peripheries=2, color=\"#58a6ff\""))
        assertFalse(dark, dark.contains("#f2f4f7"))
    }

    fun testNodeTableCarriesNamesAndSource() {
        val g = enumDot
        assertEquals(setOf("s0", "s1", "s2"), g.nodes.keys)
        assertEquals("IDLE", g.nodes.getValue("s0").name)
        assertEquals("DONE", g.nodes.getValue("s1").name)
        assertEquals("RUN", g.nodes.getValue("s2").name)
        assertEquals("s2", g.nodes.getValue("s2").id)
        for (n in g.nodes.values) {
            assertEquals(DotNodeKind.STATE, n.kind)
            assertNull(n.type)
        }
        assertEquals("enum_fsm.sv:6.8-6.10", g.nodes.getValue("s1").src)
        val s2 = g.text.lines().single { it.trimStart().startsWith("s2 [") }
        assertTrue(s2, s2.contains("rtl_name=\"RUN\""))
        assertTrue(s2, s2.contains("rtl_src=\"enum_fsm.sv:6.8-6.10\""))
    }

    fun testNoSrcMeansNoRtlSrcAttribute() {
        val m = FsmMachine("c", "n", null, listOf(FsmState(0, "0", "A", true)), emptyList(), emptyList(), null)
        val g = FsmDot.generate(m, DotPalette.LIGHT)
        assertFalse(g.text, g.text.contains("rtl_src"))
        assertNull(g.nodes.getValue("s0").src)
    }

    fun testEscapingOfStateNames() {
        val m = FsmMachine(
            "c", "n", "a\"b.sv:1.1-1.2",
            listOf(FsmState(0, "0", "q\"x\\y", true), FsmState(1, "1", "ok", false)),
            listOf(FsmTransition(0, 1, "1")),
            listOf("s\"ig"), null,
        )
        val g = FsmDot.generate(m, DotPalette.LIGHT)
        assertTrue(g.text, g.text.contains("label=\"q\\\"x\\\\y\""))
        assertTrue(g.text, g.text.contains("rtl_name=\"q\\\"x\\\\y\""))
        assertTrue(g.text, g.text.contains("rtl_src=\"a\\\"b.sv:1.1-1.2\""))
        assertTrue(g.text, g.text.contains("label=\"s\\\"ig\""))
        assertEquals("q\"x\\y", g.nodes.getValue("s0").name)
    }

    fun testMissingInputNameFallsBackToPosition() {
        val m = FsmMachine(
            "c", "n", null, listOf(FsmState(0, "0", "A", true), FsmState(1, "1", "B", false)),
            listOf(FsmTransition(0, 1, "110"), FsmTransition(1, 0, "-01")), listOf("x"), null,
        )
        val dot = FsmDot.generate(m, DotPalette.LIGHT).text
        assertTrue(dot, dot.contains("s0 -> s1 [label=\"x & ?1 & !?2\"];"))
        assertTrue(dot, dot.contains("s1 -> s0 [label=\"!?1 & ?2\"];"))
    }

    fun testSelfLoopIsDrawn() {
        val m = FsmMachine(
            "c", "n", null, listOf(FsmState(0, "0", "A", true)),
            listOf(FsmTransition(0, 0, "1")), listOf("x"), null,
        )
        assertTrue(FsmDot.generate(m, DotPalette.LIGHT).text.contains("s0 -> s0 [label=\"x\"];"))
    }

    fun testOutputIsStable() {
        for (f in listOf("enum_fsm", "localparam_fsm", "arst_fsm", "two_fsm", "multibit_fsm")) {
            for (m in machine(f)) {
                val a = FsmDot.generate(m, DotPalette.LIGHT)
                val b = FsmDot.generate(m, DotPalette.LIGHT)
                assertEquals(a.text, b.text)
                assertEquals(a.nodes, b.nodes)
            }
        }
    }

    fun testMultibitConditionNames() {
        val dot = FsmDot.generate(machine("multibit_fsm").single(), DotPalette.LIGHT).text
        assertTrue(dot, dot.contains("!rst & !cmd[2]"))
        assertTrue(dot, dot.contains("!rst & cmd[2]"))
        assertTrue(dot, dot.contains("!rst & !\$eq\$"))
    }

    fun testEdgeOrderIsBySourceThenTarget() {
        val ids = edges(enumDot.text).filter { !it.contains("rtl_start") }
            .map { Regex("""s(\d+) -> s(\d+)""").find(it)!!.groupValues.drop(1).map(String::toInt) }
        assertEquals(ids.sortedWith(compareBy({ it[0] }, { it[1] })), ids)
    }
}
