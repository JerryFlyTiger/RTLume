package dev.rtlume.schematic

import junit.framework.TestCase

/** PLAN.md M23-A1: `write_json` model. Expected counts come from the fixtures in resources/schematic. */
class YosysNetlistTest : TestCase() {

    private fun load(name: String): YosysNetlist {
        val text = javaClass.getResource("/schematic/$name.json")!!.readText()
        val r = YosysNetlistParser.parse(text)
        assertTrue("parse $name: $r", r is YosysParseResult.Ok)
        return (r as YosysParseResult.Ok).netlist
    }

    private fun err(text: String): String {
        val r = YosysNetlistParser.parse(text)
        assertTrue("expected Error for: $text, got $r", r is YosysParseResult.Error)
        return (r as YosysParseResult.Error).message
    }

    fun testTopFixtureCounts() {
        val n = load("top")
        assertEquals(listOf("fsm", "leaf", "top"), n.modules.keys.toList())
        val top = n.module("top")!!
        assertEquals(7, top.ports.size)
        assertEquals(3, top.cells.size)
        assertEquals(8, top.netnames.size)
        assertEquals(4, n.module("fsm")!!.ports.size)
        assertEquals(7, n.module("fsm")!!.cells.size)
        assertEquals(10, n.module("fsm")!!.netnames.size)
        assertEquals(1, n.module("leaf")!!.cells.size)
        assertNull(n.module("nope"))
    }

    fun testCellFields() {
        val top = load("top").module("top")!!
        val and = top.cells.single { it.type == "\$and" }
        assertTrue(and.hideName)
        assertEquals("top.sv:20.14-20.19", and.src)
        assertEquals("output", and.portDirections["Y"])
        assertEquals("input", and.portDirections["A"])
        assertEquals(listOf<YosysBit>(YosysBit.Net(5)), and.connections["A"])
        assertEquals(listOf<YosysBit>(YosysBit.Net(9)), and.connections["Y"])
        assertEquals("00000000000000000000000000000001", and.parameters["A_WIDTH"])
        val leaf = top.cells.single { it.name == "u_leaf" }
        assertFalse(leaf.hideName)
        assertEquals("leaf", leaf.type)
    }

    fun testPortsAndNetnames() {
        val top = load("top").module("top")!!
        val clk = top.ports.first()
        assertEquals("clk", clk.name)
        assertEquals("input", clk.direction)
        assertEquals(listOf<YosysBit>(YosysBit.Net(2)), clk.bits)
        assertEquals("output", top.ports.single { it.name == "y" }.direction)
        val t = top.netnames.single { it.name == "t" }
        assertFalse(t.hideName)
        assertEquals(0, t.offset)
        assertFalse(t.upto)
        assertEquals(listOf<YosysBit>(YosysBit.Net(9)), t.bits)
        assertNotNull(t.src)
    }

    fun testConstantBits() {
        val comb = load("comb").module("comb")!!
        val k = comb.ports.single { it.name == "k" }
        assertEquals(listOf('0', 'x', '0', '1').map { YosysBit.Const(it) }, k.bits)
        assertEquals(8, comb.ports.single { it.name == "sum" }.bits.size)
        val fsm = load("top").module("fsm")!!
        val eq = fsm.cells.first { it.type == "\$eq" }
        assertEquals(listOf(YosysBit.Const('1'), YosysBit.Const('0')), eq.connections["B"])
    }

    fun testParamodType() {
        val ptop = load("param").module("ptop")!!
        assertEquals("\$paramod\\pleaf\\W=s32'00000000000000000000000000000100", ptop.cells.single().type)
    }

    fun testRawModuleIsTheOriginalJson() {
        val n = load("top")
        val raw = n.rawModule("top")!!
        assertTrue(raw.has("cells"))
        assertEquals(3, raw.getAsJsonObject("cells").size())
        assertNull(n.rawModule("nope"))
    }

    fun testRawModuleReturnsACopy() {
        val n = load("top")
        val first = n.rawModule("top")!!
        first.remove("cells")
        first.addProperty("junk", 1)
        val second = n.rawModule("top")!!
        assertTrue(second.has("cells"))
        assertFalse(second.has("junk"))
        assertEquals(3, second.getAsJsonObject("cells").size())
    }

    fun testNonPrimitiveAttributeValuesAreSkipped() {
        val json = """{"modules":{"m":{"attributes":{"a":"x","o":{"k":1},"l":[1,2],"n":5},
            |"cells":{"c":{"type":"t","parameters":{"P":{"q":1},"R":"1"}}}}}}""".trimMargin()
        val m = (YosysNetlistParser.parse(json) as YosysParseResult.Ok).netlist.module("m")!!
        assertEquals(mapOf("a" to "x", "n" to "5"), m.attributes)
        assertEquals(mapOf("R" to "1"), m.cells.single().parameters)
    }

    fun testNetnameOffsetAndUpto() {
        val json = """{"modules":{"m":{"netnames":{"w":{"hide_name":0,"bits":[2,3],"offset":4,"upto":1}}}}}"""
        val nn = (YosysNetlistParser.parse(json) as YosysParseResult.Ok).netlist.module("m")!!.netnames.single()
        assertEquals(4, nn.offset)
        assertTrue(nn.upto)
        assertNull(nn.src)
    }

    fun testBadInputNotJson() {
        err("this is { not json")
        err("")
    }

    fun testBadInputMissingModules() {
        assertTrue(err("""{"creator":"x"}""").contains("modules"))
        err("[]")
        err("""{"modules":[]}""")
    }

    fun testBadInputWrongFieldTypes() {
        err("""{"modules":{"m":{"ports":{"a":{"direction":"input","bits":"x"}}}}}""")
        err("""{"modules":{"m":{"ports":{"a":{"direction":"input","bits":[{"x":1}]}}}}}""")
        err("""{"modules":{"m":{"ports":{"a":{"direction":"input","bits":["q"]}}}}}""")
        err("""{"modules":{"m":{"ports":{"a":{"direction":7,"bits":[1]}}}}}""")
        err("""{"modules":{"m":{"cells":{"c":{"type":"t","connections":{"A":3}}}}}}""")
        err("""{"modules":{"m":{"cells":[]}}}""")
        err("""{"modules":{"m":"x"}}""")
    }
}
