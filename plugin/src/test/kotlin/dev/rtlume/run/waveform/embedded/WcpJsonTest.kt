package dev.rtlume.run.waveform.embedded

import com.google.gson.JsonParser
import junit.framework.TestCase

class WcpJsonTest : TestCase() {

    private fun json(s: String) = JsonParser.parseString(s)

    fun testSyntheticGreetingShape() {
        val obj = json(WcpJson.SYNTHETIC_GREETING).asJsonObject
        assertEquals("greeting", obj.get("type").asString)
        assertEquals("0", obj.get("version").asString)
        assertEquals(16, obj.get("commands").asJsonArray.size())
    }

    fun testSyntheticGreetingCommandsExact() {
        val cmds = json(WcpJson.SYNTHETIC_GREETING).asJsonObject.get("commands").asJsonArray.map { it.asString }
        assertEquals(
            listOf(
                "add_variables", "set_viewport_to", "cursor_set", "reload", "add_scope", "add_items",
                "get_item_list", "set_item_color", "get_item_info", "clear_item", "focus_item", "clear",
                "load", "zoom_to_fit", "add_markers", "set_viewport_range_to",
            ),
            cmds,
        )
    }

    fun testSyntheticGreetingContainsAllRequiredBySlang() {
        val cmds = json(WcpJson.SYNTHETIC_GREETING).asJsonObject.get("commands").asJsonArray.map { it.asString }.toSet()
        assertEquals(setOf("add_items", "get_item_list", "get_item_info", "focus_item", "load"), WcpJson.REQUIRED_BY_SLANG)
        assertTrue(cmds.containsAll(WcpJson.REQUIRED_BY_SLANG))
    }

    fun testSyntheticGreetingClassifiesAsGreetingVersion0() {
        val m = WcpJson.classifySlang(WcpJson.SYNTHETIC_GREETING)
        assertTrue(m is WcpJson.SlangMessage.Greeting)
        assertEquals("0", (m as WcpJson.SlangMessage.Greeting).version)
        assertEquals(16, m.commands.size)
    }

    fun testClassifySlangGreeting() {
        val m = WcpJson.classifySlang("""{"type":"greeting","version":"0","commands":["waveforms_loaded","add_drivers"]}""")
        assertEquals(WcpJson.SlangMessage.Greeting("0", listOf("waveforms_loaded", "add_drivers")), m)
    }

    fun testClassifySlangCommand() {
        assertEquals(
            WcpJson.SlangMessage.Command("load"),
            WcpJson.classifySlang("""{"type":"command","command":"load","source":"/a.vcd"}"""),
        )
        assertEquals(
            WcpJson.SlangMessage.Command("add_items"),
            WcpJson.classifySlang("""{"type":"command","command":"add_items","items":["a"],"recursive":true}"""),
        )
    }

    fun testClassifySlangMalformed() {
        val bad = listOf(
            "", "not json", "{", "[]", "42", "null", "{}",
            """{"type":"command"}""",
            """{"type":"command","command":5}""",
            """{"type":"greeting"}""",
            """{"type":"greeting","version":"0"}""",
            """{"type":"greeting","version":0,"commands":[]}""",
            """{"type":"response","command":"ack"}""",
        )
        for (b in bad) assertSame("input: $b", WcpJson.SlangMessage.Malformed, WcpJson.classifySlang(b))
    }

    fun testClassifyViewer() {
        assertSame(WcpJson.ViewerMessage.Greeting, WcpJson.classifyViewer("""{"type":"greeting","version":"0","commands":[]}"""))
        assertSame(WcpJson.ViewerMessage.Response, WcpJson.classifyViewer("""{"type":"response","command":"ack"}"""))
        assertSame(WcpJson.ViewerMessage.Error, WcpJson.classifyViewer("""{"type":"error","error":"x","arguments":[],"message":"m"}"""))
        assertEquals(
            WcpJson.ViewerMessage.Event("waveforms_loaded"),
            WcpJson.classifyViewer("""{"type":"event","event":"waveforms_loaded","source":"u"}"""),
        )
        assertEquals(
            WcpJson.ViewerMessage.Event("add_drivers"),
            WcpJson.classifyViewer("""{"type":"event","event":"add_drivers","variable":"a.b"}"""),
        )
    }

    fun testClassifyViewerMalformed() {
        val bad = listOf("", "garbage", "[1]", "{}", """{"type":"event"}""", """{"type":"event","event":1}""", """{"type":"command","command":"load"}""")
        for (b in bad) assertSame("input: $b", WcpJson.ViewerMessage.Malformed, WcpJson.classifyViewer(b))
    }

    fun testGreetingWithNonArrayCommandsIsMalformed() {
        assertSame(
            WcpJson.SlangMessage.Malformed,
            WcpJson.classifySlang("""{"type":"greeting","version":"0","commands":"x"}"""),
        )
    }

    fun testGreetingWithMixedCommandsKeepsOnlyStrings() {
        // Existing semantics: non-string elements are skipped, not an error.
        assertEquals(
            WcpJson.SlangMessage.Greeting("0", listOf("ok")),
            WcpJson.classifySlang("""{"type":"greeting","version":"0","commands":[{"a":1},1,"ok"]}"""),
        )
    }

    fun testLoadSourceRejectsEventShape() {
        assertNull(WcpJson.loadSource("""{"type":"event","command":"load","source":"x"}"""))
    }

    fun testWaveformsLoadedSourceRejectsCommandShape() {
        assertNull(WcpJson.waveformsLoadedSource("""{"type":"command","event":"waveforms_loaded","source":"x"}"""))
    }

    fun testLoadSource() {
        assertEquals("/a/b.vcd", WcpJson.loadSource("""{"type":"command","command":"load","source":"/a/b.vcd"}"""))
        assertNull(WcpJson.loadSource("""{"type":"command","command":"add_items","source":"x"}"""))
        assertNull(WcpJson.loadSource("""{"type":"command","command":"load"}"""))
        assertNull(WcpJson.loadSource("""{"type":"command","command":"load","source":3}"""))
        assertNull(WcpJson.loadSource("junk"))
    }

    fun testWaveformsLoadedSource() {
        assertEquals("http://h/x", WcpJson.waveformsLoadedSource("""{"type":"event","event":"waveforms_loaded","source":"http://h/x"}"""))
        assertNull(WcpJson.waveformsLoadedSource("""{"type":"event","event":"add_loads","source":"x"}"""))
        assertNull(WcpJson.waveformsLoadedSource("""{"type":"event","event":"waveforms_loaded"}"""))
        assertNull(WcpJson.waveformsLoadedSource("junk"))
    }

    fun testRewriteLoadSourceKeepsOtherFields() {
        val out = WcpJson.rewriteLoadSource("""{"type":"command","command":"load","source":"/a.vcd","extra":[1,2,{"k":null}]}""", "http://h/1")
        assertNotNull(out)
        assertEquals(json("""{"type":"command","command":"load","source":"http://h/1","extra":[1,2,{"k":null}]}"""), json(out!!))
    }

    fun testRewriteLoadSourceRejectsNonLoad() {
        assertNull(WcpJson.rewriteLoadSource("""{"type":"command","command":"clear"}""", "u"))
        assertNull(WcpJson.rewriteLoadSource("junk", "u"))
        assertNull(WcpJson.rewriteLoadSource("""{"type":"command","command":"load"}""", "u"))
    }

    fun testRewriteWaveformsLoadedSourceKeepsOtherFields() {
        val out = WcpJson.rewriteWaveformsLoadedSource("""{"type":"event","event":"waveforms_loaded","source":"http://h/1","n":7}""", "/a.vcd")
        assertNotNull(out)
        assertEquals(json("""{"type":"event","event":"waveforms_loaded","source":"/a.vcd","n":7}"""), json(out!!))
    }

    fun testRewriteWaveformsLoadedSourceRejectsOtherEvents() {
        assertNull(WcpJson.rewriteWaveformsLoadedSource("""{"type":"event","event":"add_loads","source":"x"}""", "u"))
        assertNull(WcpJson.rewriteWaveformsLoadedSource("junk", "u"))
    }
}
