package dev.rtlume.schematic.fsm

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import junit.framework.TestCase

/** PLAN.md M23-A2: `$fsm` cell decoding, checked row by row against the `fsm_info` output of the same yosys run. */
class YosysFsmDecoderTest : TestCase() {

    /** One FSM block of an `fsm_info` dump, as yosys printed it (MSB-left constants). */
    private class Info(
        val cellName: String,
        val inputs: List<String>,
        val states: List<Pair<String, Boolean>>,
        val rows: List<Triple<Int, String, Int>>,
        val rowStateOut: List<Int>,
    )

    private fun resource(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/schematic/fsm/$name")) { "missing fixture $name" }
            .bufferedReader().use { it.readText() }

    private fun module(fixture: String): JsonObject {
        val modules = JsonParser.parseString(resource("$fixture.json")).asJsonObject.getAsJsonObject("modules")
        return modules.entrySet().map { it.value.asJsonObject }.single { m ->
            m.getAsJsonObject("cells").entrySet().any { it.value.asJsonObject.get("type").asString == "\$fsm" }
        }
    }

    private fun parseInfo(fixture: String): List<Info> {
        val out = ArrayList<Info>()
        val lines = resource("$fixture.info.txt").lines()
        var i = 0
        while (i < lines.size) {
            val head = Regex("""^\s+Information on FSM (\S+) \(""").find(lines[i])
            if (head == null) {
                i++
                continue
            }
            val cell = head.groupValues[1]
            val inputs = ArrayList<String>()
            val states = ArrayList<Pair<String, Boolean>>()
            val rows = ArrayList<Triple<Int, String, Int>>()
            val outs = ArrayList<Int>()
            var section = ""
            i++
            while (i < lines.size && !lines[i].startsWith("---")) {
                val l = lines[i]
                when {
                    l.contains("Input signals:") -> section = "in"
                    l.contains("Output signals:") -> section = "out"
                    l.contains("State encoding:") -> section = "enc"
                    l.contains("Transition Table") -> section = "tt"
                    section == "in" -> Regex("""^\s+\d+: (.*)$""").find(l)?.let {
                        inputs += it.groupValues[1].removePrefix("\\").replace(" [", "[")
                    }
                    section == "enc" -> Regex("""^\s+(\d+):\s+\d+'([01\-x]*)(\s+<RESET STATE>)?\s*$""").find(l)?.let {
                        states += it.groupValues[2] to it.groupValues[3].isNotEmpty()
                    }
                    section == "tt" -> Regex("""^\s+\d+:\s+(\d+) (\d+)'([01\-x]*)\s+->\s+(\d+) (\d+)'([01\-x]+)""").find(l)?.let {
                        // fsm_info prints ctrl_in MSB-left; position 0 of our string is the first input.
                        rows += Triple(it.groupValues[1].toInt(), it.groupValues[3].reversed(), it.groupValues[4].toInt())
                        outs += it.groupValues[4].toInt()
                    }
                }
                i++
            }
            out += Info(cell, inputs, states, rows, outs)
        }
        return out
    }

    private fun decodeAll(fixture: String): List<FsmMachine> =
        YosysFsmDecoder.decode(module(fixture)).map {
            assertTrue("decode error in $fixture: $it", it is FsmDecodeResult.Ok)
            (it as FsmDecodeResult.Ok).machine
        }

    private fun checkAgainstInfo(fixture: String, expectedStates: Int, expectedRows: Int, expectedFsms: Int = 1) {
        val infos = parseInfo(fixture)
        val machines = decodeAll(fixture)
        assertEquals(expectedFsms, infos.size)
        assertEquals(expectedFsms, machines.size)
        for (info in infos) {
            val m = machines.single { it.cellName == info.cellName }
            assertEquals(expectedStates, m.states.size)
            assertEquals(info.states.map { it.first }, m.states.map { it.encoding })
            assertEquals(info.states.map { it.second }, m.states.map { it.isReset })
            assertEquals(1, m.states.count { it.isReset })
            assertEquals(info.inputs, m.ctrlInNames)
            if (expectedRows >= 0) assertEquals(expectedRows, m.transitions.size)
            assertEquals(info.rows.size, m.transitions.size)
            info.rows.forEachIndexed { r, (from, ctrl, to) ->
                val t = m.transitions[r]
                assertEquals("row $r from", from, t.from)
                assertEquals("row $r ctrl_in", ctrl, t.ctrlIn)
                assertEquals("row $r to", to, t.to)
            }
        }
    }

    fun testEnumFsmMatchesFsmInfo() {
        checkAgainstInfo("enum_fsm", 3, 7)
        val m = decodeAll("enum_fsm").single()
        assertEquals("st", m.name)
        assertEquals("enum_fsm.sv:6.8-6.10", m.src)
        assertEquals(listOf("rst", "go"), m.ctrlInNames)
        // 00 = IDLE (reset), 10 = DONE, 01 = RUN (enum_value_<code>, code MSB-left).
        assertEquals(listOf("IDLE", "DONE", "RUN"), m.states.map { it.name })
        assertNull(m.asyncReset)
    }

    fun testEnumFsmDontCareRows() {
        val m = decodeAll("enum_fsm").single()
        // fsm_info row 2 is `2'-1`: go is don't care, rst is 1.
        assertEquals("1-", m.transitions[2].ctrlIn)
        // row 5 is `2'-0`.
        assertEquals("0-", m.transitions[5].ctrlIn)
    }

    fun testNoEnumNamesFallBackToVerilogConstants() {
        checkAgainstInfo("localparam_fsm", 3, parseInfo("localparam_fsm").single().rows.size)
        val m = decodeAll("localparam_fsm").single()
        // fsm_info: 2'00 (reset), 2'10, 2'01 in discovery order; the name is the code, not the discovery index.
        assertEquals(listOf("2'b00", "2'b10", "2'b01"), m.states.map { it.name })
        // The codes are the localparam values of the .sv source.
        val values = Regex("""(\w+) = 2'd(\d)""").findAll(resource("localparam_fsm.sv"))
            .associate { it.groupValues[1] to it.groupValues[2].toInt().toString(2).padStart(2, '0') }
        assertEquals("2'b" + values.getValue("S_IDLE"), m.states.single { it.isReset }.name)
        assertEquals("2'b" + values.getValue("S_RUN"), m.states[2].name)
        assertEquals("2'b" + values.getValue("S_DONE"), m.states[1].name)
        assertEquals(listOf("rst", "go", "stop"), m.ctrlInNames)
    }

    fun testStateBitsWiderThanStateIndexBits() {
        // st is 8 bits wide with 3 states: STATE_BITS = 8, STATE_NUM_LOG2 = 2.
        val rows = parseInfo("wide_fsm").single().rows.size
        checkAgainstInfo("wide_fsm", 3, rows)
        val m = decodeAll("wide_fsm").single()
        assertEquals(listOf("8'b00000000", "8'b00000010", "8'b00000001"), m.states.map { it.name })
        assertEquals(listOf("rst", "go"), m.ctrlInNames)
    }

    fun testResetStateThatIsNotTheFirstOne() {
        val rows = parseInfo("syncdone_fsm").single().rows.size
        checkAgainstInfo("syncdone_fsm", 3, rows)
        val m = decodeAll("syncdone_fsm").single()
        assertEquals(1, m.states.single { it.isReset }.index)
        assertEquals("DONE", m.states[1].name)
        assertEquals(listOf(false, true, false), m.states.map { it.isReset })
    }

    fun testResetIsGuessedOnlyWithoutAsyncReset() {
        val sync = decodeAll("enum_fsm").single()
        assertTrue(sync.resetIsGuessed)
        assertNull(sync.asyncResetActiveHigh)
        val async = decodeAll("arst_fsm").single()
        assertFalse(async.resetIsGuessed)
        assertEquals(true, async.asyncResetActiveHigh)
    }

    fun testAliasNameBitPrefersPortName() {
        // `wire go = cmd[3]`: cmd is a port, go is not.
        checkAgainstInfo("alias_fsm", 3, 7)
        val m = decodeAll("alias_fsm").single()
        assertEquals(listOf("rst", "cmd[3]"), m.ctrlInNames)
    }

    fun testAsyncResetFsm() {
        checkAgainstInfo("arst_fsm", 3, 4)
        val m = decodeAll("arst_fsm").single()
        assertEquals("rst", m.asyncReset)
        assertEquals(listOf("go"), m.ctrlInNames)
    }

    fun testTwoFsmsInOneModule() {
        // The two FSMs have different row counts (7 and 8); each is compared to its own fsm_info block.
        checkAgainstInfo("two_fsm", 3, -1, expectedFsms = 2)
        assertEquals(setOf(7, 8), decodeAll("two_fsm").map { it.transitions.size }.toSet())
        val ms = decodeAll("two_fsm")
        assertEquals(listOf("sa", "sb"), ms.map { it.name })
        assertEquals(listOf("A0", "A1", "A2"), ms[0].states.map { it.name }.sorted())
        assertEquals(listOf("B0", "B1", "B2"), ms[1].states.map { it.name }.sorted())
        assertEquals(listOf("a", "rst"), ms[0].ctrlInNames.sorted())
        assertEquals(listOf("b", "rst"), ms[1].ctrlInNames.sorted())
        // The two cells keep distinct sources.
        assertEquals("two_fsm.sv:4.8-4.10", ms[0].src)
        assertEquals("two_fsm.sv:5.8-5.10", ms[1].src)
    }

    fun testMultibitFsm() {
        checkAgainstInfo("multibit_fsm", 5, 13)
        val m = decodeAll("multibit_fsm").single()
        // cmd is a 3-bit net; the FSM reads only cmd[2] (connection bit order, not net bit order).
        assertEquals(4, m.ctrlInNames.size)
        assertEquals("rst", m.ctrlInNames[0])
        assertEquals("cmd[2]", m.ctrlInNames[1])
        assertEquals("ack", m.ctrlInNames[2])
        assertTrue(m.ctrlInNames[3].startsWith("\$eq\$"))
        assertEquals(listOf("IDLE", "FIN", "EXEC", "LOAD", "WAIT").sorted(), m.states.map { it.name }.sorted())
        assertEquals("IDLE", m.states.single { it.isReset }.name)
    }

    // ---- hand-written small cells -------------------------------------------------------------

    /** 2 states (codes 0 and 1, reset 0), 1 ctrl_in, 2 rows: `0 -[1]-> 1` and `1 -[-]-> 0`. */
    private fun smallModule(
        params: Map<String, Any> = emptyMap(),
        connections: Map<String, List<Any>> = emptyMap(),
        netnames: String = """{"go":{"hide_name":0,"bits":[7],"attributes":{}}}""",
        ports: String? = null,
    ): JsonObject {
        val p = linkedMapOf<String, Any>(
            "STATE_BITS" to "00000000000000000000000000000001",
            "STATE_NUM" to "00000000000000000000000000000010",
            "STATE_NUM_LOG2" to "00000000000000000000000000000001",
            "STATE_RST" to "00000000000000000000000000000000",
            "CTRL_IN_WIDTH" to "00000000000000000000000000000001",
            "CTRL_OUT_WIDTH" to "00000000000000000000000000000001",
            "TRANS_NUM" to "00000000000000000000000000000010",
            "STATE_TABLE" to "10",
            "TRANS_TABLE" to "1-010110",
            "NAME" to "\\small",
        )
        p.putAll(params)
        val c = linkedMapOf<String, List<Any>>("CTRL_IN" to listOf(7), "ARST" to listOf("0"))
        c.putAll(connections)
        val cell = JsonObject()
        cell.addProperty("type", "\$fsm")
        val po = JsonObject()
        for ((k, v) in p) if (v is Number) po.addProperty(k, v) else po.addProperty(k, v as String)
        cell.add("parameters", po)
        val attrs = JsonObject()
        attrs.addProperty("src", "x.sv:1.1-1.2")
        cell.add("attributes", attrs)
        val co = JsonObject()
        for ((k, v) in c) {
            val a = JsonArray()
            for (b in v) if (b is Number) a.add(b) else a.add(b as String)
            co.add(k, a)
        }
        cell.add("connections", co)
        val cells = JsonObject()
        cells.add("\$fsm\$small", cell)
        val m = JsonObject()
        m.add("cells", cells)
        m.add("netnames", JsonParser.parseString(netnames))
        if (ports != null) m.add("ports", JsonParser.parseString(ports))
        return m
    }

    private fun single(m: JsonObject): FsmDecodeResult = YosysFsmDecoder.decode(m).single()

    fun testSmallCellBaseline() {
        val r = single(smallModule()) as FsmDecodeResult.Ok
        val m = r.machine
        assertEquals("small", m.name)
        assertEquals(listOf("0", "1"), m.states.map { it.encoding })
        assertEquals(listOf(FsmTransition(0, 1, "1"), FsmTransition(1, 0, "-")), m.transitions)
        assertEquals(listOf("go"), m.ctrlInNames)
    }

    fun testIntegerParametersAreAccepted() {
        val r = single(
            smallModule(
                params = mapOf(
                    "STATE_BITS" to 1, "STATE_NUM" to 2, "STATE_NUM_LOG2" to 1, "STATE_RST" to 1,
                    "CTRL_IN_WIDTH" to 1, "CTRL_OUT_WIDTH" to 1, "TRANS_NUM" to 2,
                    "STATE_TABLE" to 2, "TRANS_TABLE" to 0b11010110,
                ),
            ),
        ) as FsmDecodeResult.Ok
        assertEquals(listOf("0", "1"), r.machine.states.map { it.encoding })
        assertEquals(1, r.machine.states.single { it.isReset }.index)
        assertEquals(listOf(FsmTransition(0, 1, "1"), FsmTransition(1, 0, "1")), r.machine.transitions)
    }

    fun testDontCareLetterXIsFolded() {
        val r = single(smallModule(params = mapOf("TRANS_TABLE" to "1x010110"))) as FsmDecodeResult.Ok
        assertEquals("-", r.machine.transitions[1].ctrlIn)
    }

    fun testNetOffsetAndUptoName() {
        val nets = """{
            "bus":{"hide_name":0,"bits":[5,6,7],"offset":4,"attributes":{}},
            "ubus":{"hide_name":0,"bits":[9,10,11],"offset":2,"upto":1,"attributes":{}}
        }"""
        // bus[6], bus[5] (offset 4, bit 7 is index 2) ...
        val a = single(smallModule(netnames = nets)) as FsmDecodeResult.Ok
        assertEquals(listOf("bus[6]"), a.machine.ctrlInNames)
        // upto: index 0 (bit 9) is the high end, 2 + (3 - 1 - 0) = 4.
        val b = single(smallModule(connections = mapOf("CTRL_IN" to listOf(9)), netnames = nets)) as FsmDecodeResult.Ok
        assertEquals(listOf("ubus[4]"), b.machine.ctrlInNames)
        val c = single(smallModule(connections = mapOf("CTRL_IN" to listOf(11)), netnames = nets)) as FsmDecodeResult.Ok
        assertEquals(listOf("ubus[2]"), c.machine.ctrlInNames)
    }

    fun testVisibleNameBeatsHiddenAndConstantsAndUnknownBits() {
        val nets = """{
            "${'$'}hidden":{"hide_name":1,"bits":[7],"attributes":{}},
            "shown":{"hide_name":0,"bits":[7],"attributes":{}}
        }"""
        val a = single(smallModule(netnames = nets)) as FsmDecodeResult.Ok
        assertEquals(listOf("shown"), a.machine.ctrlInNames)
        val b = single(smallModule(connections = mapOf("CTRL_IN" to listOf("1")), netnames = nets)) as FsmDecodeResult.Ok
        assertEquals(listOf("1"), b.machine.ctrlInNames)
        val c = single(smallModule(connections = mapOf("CTRL_IN" to listOf(99)), netnames = nets)) as FsmDecodeResult.Ok
        assertEquals(listOf("?99"), c.machine.ctrlInNames)
    }

    fun testBadInputYieldsErrorNotException() {
        val bad = listOf(
            smallModule(params = mapOf("STATE_TABLE" to "100")),
            smallModule(params = mapOf("TRANS_TABLE" to "1-0101")),
            // non-bit character in the table
            smallModule(params = mapOf("TRANS_TABLE" to "1-01011z")),
            smallModule(params = mapOf("STATE_NUM" to "00000000000000000000000000000000")),
            smallModule(params = mapOf("CTRL_IN_WIDTH" to "00000000000000000000000000000010")),
            smallModule(connections = mapOf("CTRL_IN" to listOf(7, 8))),
        )
        for (m in bad) assertTrue(single(m).toString(), single(m) is FsmDecodeResult.Error)
        // Missing parameter and missing connection.
        val noParam = smallModule()
        noParam.getAsJsonObject("cells").getAsJsonObject("\$fsm\$small").getAsJsonObject("parameters").remove("TRANS_NUM")
        assertTrue(single(noParam) is FsmDecodeResult.Error)
        val noConn = smallModule()
        noConn.getAsJsonObject("cells").getAsJsonObject("\$fsm\$small").getAsJsonObject("connections").remove("CTRL_IN")
        val missing = single(noConn)
        assertTrue(missing.toString(), missing is FsmDecodeResult.Error)
        assertTrue(missing.toString(), (missing as FsmDecodeResult.Error).message.contains("missing CTRL_IN"))
    }

    fun testResetStateOutOfRangeOrAllOnesMeansNoReset() {
        // yosys writes reset_state -1 (32 ones) when it found none; a value past STATE_NUM is treated the same.
        // 2^32 would become 0 in toInt(), which is a valid state: it must not.
        for (rst in listOf("1".repeat(32), "00000000000000000000000000000011", "1" + "0".repeat(32))) {
            val r = single(smallModule(params = mapOf("STATE_RST" to rst)))
            assertTrue(r.toString(), r is FsmDecodeResult.Ok)
            val m = (r as FsmDecodeResult.Ok).machine
            assertEquals(listOf(false, false), m.states.map { it.isReset })
            assertFalse(m.resetIsGuessed)
        }
        // A JSON number -1 as well.
        val n = single(smallModule(params = mapOf("STATE_RST" to -1))) as FsmDecodeResult.Ok
        assertTrue(n.machine.states.none { it.isReset })
    }

    fun testMissingCtrlInKeyIsEmptyOnlyWhenWidthIsZero() {
        // Two rows without control inputs: state_in(1) state_out(1) ctrl_out(1) = 3 bits per row, row 1 on the left.
        val zero = smallModule(
            params = mapOf(
                "CTRL_IN_WIDTH" to "00000000000000000000000000000000",
                "TRANS_TABLE" to "100" + "010",
            ),
        )
        zero.getAsJsonObject("cells").getAsJsonObject("\$fsm\$small").getAsJsonObject("connections").remove("CTRL_IN")
        val r = single(zero)
        assertTrue(r.toString(), r is FsmDecodeResult.Ok)
        val m = (r as FsmDecodeResult.Ok).machine
        assertEquals(emptyList<String>(), m.ctrlInNames)
        assertEquals(listOf(FsmTransition(0, 1, ""), FsmTransition(1, 0, "")), m.transitions)
    }

    fun testSizeGuards() {
        val bad = listOf(
            // Would decode as two states with empty codes if the guard were missing.
            smallModule(params = mapOf("STATE_BITS" to "00000000000000000000000000000000", "STATE_TABLE" to "")),
            // Decodes fine without the limit: 4097 states, all code 0.
            // (STATE_NUM_LOG2 13 and no rows, so only the STATE_NUM limit can reject it.)
            smallModule(params = mapOf("STATE_NUM" to 4097, "STATE_NUM_LOG2" to 13, "TRANS_NUM" to 0, "TRANS_TABLE" to "", "STATE_TABLE" to "0".repeat(4097))),
            // STATE_BITS 0 with a huge state count must not try to allocate.
            smallModule(params = mapOf("STATE_BITS" to 0, "STATE_NUM" to (1 shl 29), "STATE_NUM_LOG2" to 29)),
            // The number does not fit in the 2 bits STATE_TABLE has room for.
            smallModule(params = mapOf("STATE_TABLE" to 8)),
            // 2^32 + 1 would wrap to 1 in an Int and look valid.
            smallModule(params = mapOf("CTRL_OUT_WIDTH" to 4294967297L)),
        )
        for (m in bad) assertTrue(single(m).toString(), single(m) is FsmDecodeResult.Error)
        // The limit itself is accepted.
        val limit = single(
            smallModule(params = mapOf("STATE_NUM" to 4096, "STATE_NUM_LOG2" to 12, "TRANS_NUM" to 0, "TRANS_TABLE" to "", "STATE_TABLE" to "0".repeat(4096))),
        )
        assertTrue(limit.toString(), limit is FsmDecodeResult.Ok)
    }

    /** One state, every width 0: rows are empty strings, so any TRANS_NUM decodes if the limit is missing. */
    private fun zeroWidthRows(transNum: Int): JsonObject = smallModule(
        params = mapOf(
            "STATE_BITS" to 1, "STATE_NUM" to 1, "STATE_NUM_LOG2" to 0, "STATE_RST" to 0,
            "CTRL_IN_WIDTH" to 0, "CTRL_OUT_WIDTH" to 0, "TRANS_NUM" to transNum,
            "STATE_TABLE" to "0", "TRANS_TABLE" to "",
        ),
        connections = mapOf("CTRL_IN" to emptyList()),
    )

    fun testTransitionCountLimit() {
        val over = single(zeroWidthRows(65537))
        assertTrue(over.toString(), over is FsmDecodeResult.Error)
        val atLimit = single(zeroWidthRows(65536))
        assertTrue(atLimit.toString(), atLimit is FsmDecodeResult.Ok)
        assertEquals(65536, (atLimit as FsmDecodeResult.Ok).machine.transitions.size)
    }

    fun testStateNumLog2MustIndexAllStates() {
        // 3 states cannot be indexed by 0 bits (the table would be sliced into empty indices).
        val tooNarrow = single(
            smallModule(
                params = mapOf(
                    "STATE_NUM" to 3, "STATE_NUM_LOG2" to 0, "STATE_TABLE" to "000",
                    "TRANS_NUM" to 0, "TRANS_TABLE" to "",
                ),
            ),
        )
        assertTrue(tooNarrow.toString(), tooNarrow is FsmDecodeResult.Error)
        assertTrue(tooNarrow.toString(), (tooNarrow as FsmDecodeResult.Error).message.contains("STATE_NUM_LOG2"))
        // 4096 states need 12 index bits; 11 is one short and must not be waved through.
        val big = single(
            smallModule(
                params = mapOf(
                    "STATE_NUM" to 4096, "STATE_NUM_LOG2" to 11, "STATE_TABLE" to "0".repeat(4096),
                    "TRANS_NUM" to 0, "TRANS_TABLE" to "",
                ),
            ),
        )
        assertTrue(big.toString(), big is FsmDecodeResult.Error)
        assertTrue(big.toString(), (big as FsmDecodeResult.Error).message.contains("STATE_NUM_LOG2"))
        // 31 index bits: `1 shl 31` is negative, so the shift must not decide this either.
        val w31 = single(
            smallModule(
                params = mapOf(
                    "STATE_NUM" to 3, "STATE_NUM_LOG2" to 31, "STATE_TABLE" to "000",
                    "TRANS_NUM" to 0, "TRANS_TABLE" to "",
                ),
            ),
        )
        assertTrue(w31.toString(), w31 is FsmDecodeResult.Ok)
        // 32 index bits cover 3 states; `1 shl 32` is 1 in an Int, so the shift must not decide this.
        val wide = single(
            smallModule(
                params = mapOf(
                    "STATE_NUM" to 3, "STATE_NUM_LOG2" to 32, "STATE_TABLE" to "000",
                    "TRANS_NUM" to 0, "TRANS_TABLE" to "",
                ),
            ),
        )
        assertTrue(wide.toString(), wide is FsmDecodeResult.Ok)
        // One bit short: 3 states need 2 index bits, not 1.
        val oneShort = single(
            smallModule(
                params = mapOf(
                    "STATE_NUM" to 3, "STATE_NUM_LOG2" to 1, "STATE_TABLE" to "000",
                    "TRANS_NUM" to 0, "TRANS_TABLE" to "",
                ),
            ),
        )
        assertTrue(oneShort.toString(), oneShort is FsmDecodeResult.Error)
        assertTrue(oneShort.toString(), (oneShort as FsmDecodeResult.Error).message.contains("STATE_NUM_LOG2"))
        val exact = single(
            smallModule(
                params = mapOf(
                    "STATE_NUM" to 4, "STATE_NUM_LOG2" to 2, "STATE_TABLE" to "0000",
                    "TRANS_NUM" to 0, "TRANS_TABLE" to "",
                ),
            ),
        )
        assertTrue(exact.toString(), exact is FsmDecodeResult.Ok)
    }

    fun testAsyncResetPolarity() {
        for ((bit, expected) in listOf("1" to true, "0" to false)) {
            val r = single(smallModule(params = mapOf("ARST_POLARITY" to bit), connections = mapOf("ARST" to listOf(7))))
            val m = (r as FsmDecodeResult.Ok).machine
            assertEquals("go", m.asyncReset)
            assertEquals(expected, m.asyncResetActiveHigh)
            assertFalse(m.resetIsGuessed)
        }
        // No parameter: the polarity is unknown. No async reset: null whatever the parameter says.
        val unknown = single(smallModule(connections = mapOf("ARST" to listOf(7)))) as FsmDecodeResult.Ok
        assertNull(unknown.machine.asyncResetActiveHigh)
        val none = single(smallModule(params = mapOf("ARST_POLARITY" to "1"))) as FsmDecodeResult.Ok
        assertNull(none.machine.asyncReset)
        assertNull(none.machine.asyncResetActiveHigh)
    }

    fun testBitNameRule() {
        fun names(nets: String, ports: String?, bit: Int = 7): String {
            val r = single(smallModule(connections = mapOf("CTRL_IN" to listOf(bit)), netnames = nets, ports = ports))
            return (r as FsmDecodeResult.Ok).machine.ctrlInNames.single()
        }
        // 1. A port beats a narrower non-port net.
        val portVsNarrow = """{
            "alias1":{"hide_name":0,"bits":[7],"attributes":{}},
            "bus":{"hide_name":0,"bits":[5,6,7],"attributes":{}}
        }"""
        assertEquals("bus[2]", names(portVsNarrow, """{"bus":{"direction":"input","bits":[5,6,7]}}"""))
        // 2. No port: the net with fewer bits wins, whatever the JSON order.
        val wideFirst = """{
            "wide":{"hide_name":0,"bits":[7,8],"attributes":{}},
            "narrow":{"hide_name":0,"bits":[7],"attributes":{}}
        }"""
        assertEquals("narrow", names(wideFirst, null))
        val narrowFirst = """{
            "narrow":{"hide_name":0,"bits":[7],"attributes":{}},
            "wide":{"hide_name":0,"bits":[7,8],"attributes":{}}
        }"""
        assertEquals("narrow", names(narrowFirst, null))
        // 3. Same width, no port: the first in JSON order.
        val tie = """{
            "second_b":{"hide_name":0,"bits":[7],"attributes":{}},
            "first_a":{"hide_name":0,"bits":[7],"attributes":{}}
        }"""
        assertEquals("second_b", names(tie, null))
        // 4. Two ports cover the bit: the narrower one.
        val twoPorts = """{
            "pw":{"hide_name":0,"bits":[7,8],"attributes":{}},
            "pn":{"hide_name":0,"bits":[7],"attributes":{}}
        }"""
        assertEquals("pn", names(twoPorts, """{"pw":{"direction":"input","bits":[7,8]},"pn":{"direction":"input","bits":[7]}}"""))
        // 5. A hidden net named like a port does not win over a visible one.
        val hiddenPort = """{
            "p":{"hide_name":1,"bits":[7],"attributes":{}},
            "shown":{"hide_name":0,"bits":[7,8],"attributes":{}}
        }"""
        assertEquals("shown[0]", names(hiddenPort, """{"p":{"direction":"input","bits":[7]}}"""))
        // 6. The port comes first in JSON order and the non-port after it is narrower: the port still wins.
        val portFirst = """{
            "pbus":{"hide_name":0,"bits":[7,8],"attributes":{}},
            "inner":{"hide_name":0,"bits":[7],"attributes":{}}
        }"""
        assertEquals("pbus[0]", names(portFirst, """{"pbus":{"direction":"input","bits":[7,8]}}"""))
    }

    fun testStateIndexOutOfRangeInTransitionIsAnError() {
        // 2 states but 2-bit state indices: the row is state_in 00, ctrl 1, state_out 11 (= 3), ctrl_out 0.
        val m = smallModule(
            params = mapOf(
                "STATE_BITS" to "00000000000000000000000000000001",
                "STATE_NUM" to "00000000000000000000000000000010",
                "STATE_NUM_LOG2" to "00000000000000000000000000000010",
                "TRANS_NUM" to "00000000000000000000000000000001",
                "TRANS_TABLE" to "00" + "1" + "11" + "0",
            ),
        )
        val r = single(m)
        assertTrue(r.toString(), r is FsmDecodeResult.Error)
    }

    fun testBadCellDoesNotStopOthers() {
        val m = smallModule()
        val cells = m.getAsJsonObject("cells")
        val broken = cells.getAsJsonObject("\$fsm\$small").deepCopy()
        broken.getAsJsonObject("parameters").addProperty("STATE_TABLE", "1")
        val rebuilt = JsonObject()
        rebuilt.add("\$fsm\$broken", broken)
        for ((k, v) in cells.entrySet()) rebuilt.add(k, v)
        m.add("cells", rebuilt)
        val rs = YosysFsmDecoder.decode(m)
        assertEquals(2, rs.size)
        assertTrue(rs[0] is FsmDecodeResult.Error)
        assertEquals("\$fsm\$broken", rs[0].cellName)
        assertTrue(rs[1] is FsmDecodeResult.Ok)
    }

    fun testNonFsmCellsAndMissingCellsAreIgnored() {
        assertTrue(YosysFsmDecoder.decode(JsonObject()).isEmpty())
        val m = JsonObject()
        val cells = JsonObject()
        val c = JsonObject()
        c.addProperty("type", "\$dff")
        cells.add("\$dff\$1", c)
        m.add("cells", cells)
        assertTrue(YosysFsmDecoder.decode(m).isEmpty())
    }
}
