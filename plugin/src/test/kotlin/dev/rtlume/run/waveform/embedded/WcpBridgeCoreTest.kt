package dev.rtlume.run.waveform.embedded

import com.google.gson.JsonParser
import junit.framework.TestCase

/** Pure state-machine tests; every assertion is on the exact ordered sequence of outgoing calls. */
class WcpBridgeCoreTest : TestCase() {

    /** One shared, ordered log so cross-port ordering is asserted too. */
    private class Log {
        val entries = ArrayList<String>()
    }

    private class RecordingSlangLink(private val log: Log) : SlangLink {
        override fun send(json: String) {
            log.entries.add("S>$json")
        }
    }

    private class RecordingViewerLink(private val log: Log) : ViewerLink {
        override fun send(json: String) {
            log.entries.add("V>$json")
        }

        override fun requestShow() {
            log.entries.add("SHOW")
        }
    }

    private class FakeUrlMapper : UrlMapper {
        val urlForCalls = mutableListOf<String>()

        override fun urlFor(path: String): String {
            urlForCalls.add(path)
            return "http://127.0.0.1:1/w/" + path.trimStart('/')
        }
        override fun pathFor(url: String): String? =
            if (url.startsWith("http://127.0.0.1:1/w/")) "/" + url.removePrefix("http://127.0.0.1:1/w/") else null
    }

    private lateinit var log: Log
    private lateinit var core: WcpBridgeCore
    private lateinit var urlMapper: FakeUrlMapper
    private val urlForCalls: List<String> get() = urlMapper.urlForCalls

    override fun setUp() {
        super.setUp()
        log = Log()
        core = newCore()
    }

    private fun newCore(maxQueue: Int = WcpBridgeCore.MAX_QUEUE): WcpBridgeCore {
        urlMapper = FakeUrlMapper()
        return WcpBridgeCore(RecordingSlangLink(log), RecordingViewerLink(log), urlMapper, maxQueue)
    }

    private fun norm(s: String) = JsonParser.parseString(s).toString()

    private val greeting = """{"type":"greeting","version":"0","commands":["waveforms_loaded","goto_declaration","add_drivers","add_loads"]}"""
    private val viewerGreeting = """{"type":"greeting","version":"0","commands":["add_variables"]}"""
    private val load1 = """{"type":"command","command":"load","source":"/d/a.vcd"}"""
    private val load1Url = norm("""{"type":"command","command":"load","source":"http://127.0.0.1:1/w/d/a.vcd"}""")
    private val load2 = """{"type":"command","command":"load","source":"/d/b.vcd"}"""
    private val load2Url = norm("""{"type":"command","command":"load","source":"http://127.0.0.1:1/w/d/b.vcd"}""")
    private val addItems = """{"type":"command","command":"add_items","items":["top.a"],"recursive":false}"""
    private val loaded1Url = """{"type":"event","event":"waveforms_loaded","source":"http://127.0.0.1:1/w/d/a.vcd"}"""
    private val loaded1Path = norm("""{"type":"event","event":"waveforms_loaded","source":"/d/a.vcd"}""")

    private fun cleared(): List<String> {
        val copy = ArrayList(log.entries)
        log.entries.clear()
        return copy
    }

    // ---- 1. slang greeting ----

    fun testInitialState() {
        assertEquals(WcpBridgeCore.State.WAITING_GREETING, core.state)
        assertEquals(emptyList<String>(), log.entries)
    }

    fun testSlangGreetingRepliesSyntheticImmediatelyAndLinks() {
        core.onSlangMessage(greeting)
        assertEquals(listOf("S>" + WcpJson.SYNTHETIC_GREETING), log.entries)
        assertEquals(WcpBridgeCore.State.LINKED, core.state)
    }

    fun testSlangGreetingWrongVersionIsMalformedAndNotReplied() {
        core.onSlangMessage("""{"type":"greeting","version":"1","commands":[]}""")
        assertEquals(emptyList<String>(), log.entries)
        assertEquals(WcpBridgeCore.State.WAITING_GREETING, core.state)
        assertEquals(1, core.malformedCount)
    }

    fun testSlangGreetingMissingCommandsIsMalformedAndNotReplied() {
        core.onSlangMessage("""{"type":"greeting","version":"0"}""")
        assertEquals(emptyList<String>(), log.entries)
        assertEquals(WcpBridgeCore.State.WAITING_GREETING, core.state)
        assertEquals(1, core.malformedCount)
    }

    // ---- 2. load ----

    fun testLoadWithoutViewerQueuesRewrittenAndRequestsShow() {
        core.onSlangMessage(greeting)
        cleared()
        core.onSlangMessage(load1)
        assertEquals(listOf("SHOW"), cleared())
        assertEquals(1, core.queueSize)
        assertEquals(WcpBridgeCore.LastLoad("/d/a.vcd", "http://127.0.0.1:1/w/d/a.vcd"), core.lastLoad)
    }

    fun testLoadWithReadyViewerSendsRewrittenDirectlyAndRequestsShow() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        cleared()
        core.onSlangMessage(load1)
        assertEquals(listOf("V>$load1Url", "SHOW"), cleared())
        assertEquals(0, core.queueSize)
        assertEquals("/d/a.vcd", core.lastLoad?.path)
    }

    fun testSecondLoadWithoutViewerReplacesQueue() {
        core.onSlangMessage(greeting)
        core.onSlangMessage(load1)
        core.onSlangMessage(addItems)
        core.onSlangMessage(load2)
        assertEquals(1, core.queueSize)
        cleared()
        core.onViewerReady("v1")
        // greeting forwarded, then only the second load; the first load and add_items are gone
        assertEquals(listOf("V>$greeting", "V>$load2Url"), cleared())
        assertEquals("/d/b.vcd", core.lastLoad?.path)
    }

    fun testLoadWithoutStringSourceIsDropped() {
        core.onSlangMessage(greeting)
        cleared()
        core.onSlangMessage("""{"type":"command","command":"load"}""")
        assertEquals(emptyList<String>(), log.entries)
        assertEquals(emptyList<String>(), urlForCalls)
        assertNull(core.lastLoad)
        assertEquals(1, core.malformedCount)
    }

    // ---- 3. other commands ----

    fun testOtherCommandWithReadyViewerSentVerbatim() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        cleared()
        core.onSlangMessage(addItems)
        assertEquals(listOf("V>$addItems"), log.entries)
    }

    fun testOtherCommandWithoutViewerAndNoQueuedLoadIsDropped() {
        core.onSlangMessage(greeting)
        cleared()
        core.onSlangMessage(addItems)
        assertEquals(0, core.queueSize)
        core.onViewerReady("v1")
        assertEquals(listOf("V>$greeting"), cleared())
    }

    fun testOtherCommandAfterQueuedLoadIsQueuedBehindIt() {
        core.onSlangMessage(greeting)
        core.onSlangMessage(load1)
        core.onSlangMessage(addItems)
        assertEquals(2, core.queueSize)
        cleared()
        core.onViewerReady("v1")
        assertEquals(listOf("V>$greeting", "V>$load1Url", "V>$addItems"), cleared())
        assertEquals(0, core.queueSize)
    }

    fun testQueueCapDropsNewest() {
        val small = newCore(maxQueue = 3)
        small.onSlangMessage(greeting)
        small.onSlangMessage(load1)
        val cmds = (1..5).map { """{"type":"command","command":"add_items","items":["n$it"],"recursive":false}""" }
        cmds.forEach { small.onSlangMessage(it) }
        assertEquals(3, small.queueSize)
        cleared()
        small.onViewerReady("v1")
        assertEquals(listOf("V>$greeting", "V>$load1Url", "V>${cmds[0]}", "V>${cmds[1]}"), cleared())
    }

    fun testDefaultQueueCapIs256() {
        core.onSlangMessage(greeting)
        core.onSlangMessage(load1)
        repeat(400) { core.onSlangMessage(addItems) }
        assertEquals(256, core.queueSize)
    }

    // ---- 4. viewer ready ----

    fun testViewerReadyForwardsGreetingThenQueueInOrder() {
        core.onSlangMessage(greeting)
        core.onSlangMessage(load1)
        cleared()
        core.onViewerReady("v1")
        assertEquals(listOf("V>$greeting", "V>$load1Url"), cleared())
    }

    fun testViewerReadyWithEmptyQueueReplaysLastLoad() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1) // sent directly, queue stays empty
        core.onViewerGone("v1")
        cleared()
        core.onViewerReady("v2")
        assertEquals(listOf("V>$greeting", "V>$load1Url"), cleared())
    }

    fun testViewerReadyWithNothingToSendSendsNothing() {
        core.onViewerReady("v1")
        assertEquals(emptyList<String>(), log.entries)
    }

    fun testViewerFirstThenSlangGreetingForwardsGreetingOnArrival() {
        core.onViewerReady("v1")
        core.onSlangMessage(greeting)
        assertEquals(listOf("S>" + WcpJson.SYNTHETIC_GREETING, "V>$greeting"), cleared())
        // the viewer's reply greeting is swallowed, not forwarded
        core.onViewerMessage("v1", viewerGreeting)
        assertEquals(emptyList<String>(), log.entries)
    }

    fun testViewerReplayedLoadSwallowsMatchingWaveformsLoadedOnce() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerGone("v1")
        core.onViewerReady("v2")
        cleared()
        core.onViewerMessage("v2", viewerGreeting)
        core.onViewerMessage("v2", loaded1Url) // swallowed (matches replay)
        assertEquals(emptyList<String>(), log.entries)
        core.onViewerMessage("v2", loaded1Url) // a later real one goes through
        assertEquals(listOf("S>$loaded1Path"), cleared())
    }

    fun testSwallowOnlyMatchesReplayedUrl() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerGone("v1")
        core.onViewerReady("v2")
        cleared()
        val other = norm("""{"type":"event","event":"waveforms_loaded","source":"/d/b.vcd"}""")
        core.onViewerMessage("v2", """{"type":"event","event":"waveforms_loaded","source":"http://127.0.0.1:1/w/d/b.vcd"}""")
        assertEquals(listOf("S>$other"), cleared())
    }

    // ---- 5. viewer -> slang ----

    fun testViewerGreetingNotForwarded() {
        core.onViewerReady("v1") // viewer greetings are never forwarded to slang
        core.onViewerMessage("v1", viewerGreeting)
        assertEquals(emptyList<String>(), log.entries)
    }

    fun testResponseAndErrorDropped() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        cleared()
        core.onViewerMessage("v1", """{"type":"response","command":"ack"}""")
        core.onViewerMessage("v1", """{"type":"error","error":"e","arguments":[],"message":"m"}""")
        assertEquals(emptyList<String>(), log.entries)
    }

    fun testWaveformsLoadedSourceMappedBackToPath() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        cleared()
        core.onViewerMessage("v1", loaded1Url)
        assertEquals(listOf("S>$loaded1Path"), log.entries)
    }

    fun testWaveformsLoadedUnknownUrlForwardedVerbatim() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        cleared()
        val ev = """{"type":"event","event":"waveforms_loaded","source":"http://elsewhere/x"}"""
        core.onViewerMessage("v1", ev)
        assertEquals(listOf("S>$ev"), log.entries)
    }

    fun testOtherEventsForwardedVerbatimEachSeparately() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        cleared()
        val e1 = """{"type":"event","event":"add_drivers","variable":"top.a"}"""
        val e2 = """{"type":"event","event":"goto_declaration","variable":"top.b"}"""
        core.onViewerMessage("v1", e1)
        core.onViewerMessage("v1", e2)
        assertEquals(listOf("S>$e1", "S>$e2"), log.entries)
    }

    fun testMalformedViewerMessagesDroppedWithoutThrowing() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        cleared()
        listOf("", "not json", "{", "[1,2]", "null", "{}", """{"type":"event"}""", """{"type":"weird"}""").forEach {
            core.onViewerMessage("v1", it)
        }
        assertEquals(emptyList<String>(), log.entries)
        assertEquals(8, core.malformedCount)
        // still functional afterwards
        core.onViewerMessage("v1", loaded1Url)
        assertEquals(listOf("S>$loaded1Path"), log.entries)
    }

    fun testMalformedSlangMessagesDroppedWithoutThrowing() {
        listOf("", "not json", "{", "[1]", "null", "{}", """{"type":"command"}""").forEach { core.onSlangMessage(it) }
        assertEquals(emptyList<String>(), log.entries)
        assertEquals(7, core.malformedCount)
        core.onSlangMessage(greeting)
        assertEquals(WcpBridgeCore.State.LINKED, core.state)
    }

    fun testStaleViewerIdMessagesDropped() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onViewerGone("v1")
        core.onViewerReady("v2")
        cleared()
        core.onViewerMessage("v1", loaded1Url)
        core.onViewerMessage("nobody", """{"type":"event","event":"add_loads","variable":"x"}""")
        assertEquals(emptyList<String>(), log.entries)
    }

    fun testStaleViewerGoneDoesNotDisturbCurrentViewer() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onViewerReady("v2")
        core.onViewerGone("v1")
        cleared()
        core.onSlangMessage(addItems)
        assertEquals(listOf("V>$addItems"), log.entries)
    }

    // ---- 6/7. disconnect ----

    fun testSlangDisconnectedBreaksAndSilencesEverything() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        cleared()
        core.onSlangDisconnected()
        assertEquals(WcpBridgeCore.State.BROKEN, core.state)
        core.onViewerMessage("v1", loaded1Url)
        core.onViewerMessage("v1", """{"type":"event","event":"add_loads","variable":"x"}""")
        core.onViewerReady("v2")
        core.onViewerMessage("v2", loaded1Url)
        core.onSlangMessage(greeting)
        core.onSlangMessage(load1)
        core.onSlangMessage(addItems)
        assertEquals(emptyList<String>(), log.entries)
        assertEquals(WcpBridgeCore.State.BROKEN, core.state)
    }

    fun testSlangLinkNeverCalledAfterDisconnect() {
        core.onSlangDisconnected()
        core.onSlangMessage(greeting)
        assertTrue(log.entries.none { it.startsWith("S>") })
    }

    // ---- 8. new viewer ----

    fun testNewViewerAfterGoneRunsReadySequenceAgain() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onViewerMessage("v1", viewerGreeting) // swallowed
        core.onSlangMessage(load1)
        core.onViewerGone("v1")
        cleared()

        core.onViewerReady("v2")
        assertEquals(listOf("V>$greeting", "V>$load1Url"), cleared())
        core.onViewerMessage("v2", viewerGreeting) // swallowed again
        core.onViewerMessage("v2", loaded1Url) // swallowed (replay)
        assertEquals(emptyList<String>(), log.entries)
        core.onViewerMessage("v2", loaded1Url) // real
        assertEquals(listOf("S>$loaded1Path"), log.entries)
    }

    fun testNewLoadFromSlangClearsStaleSwallowMark() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerGone("v1")
        core.onViewerReady("v2") // replays A, marks urlA
        val loadedB = """{"type":"event","event":"waveforms_loaded","source":"http://127.0.0.1:1/w/d/b.vcd"}"""
        val loadedBPath = norm("""{"type":"event","event":"waveforms_loaded","source":"/d/b.vcd"}""")
        cleared()
        core.onViewerMessage("v2", loadedB) // not the marked url: forwarded as usual
        assertEquals(listOf("S>$loadedBPath"), cleared())
        core.onSlangMessage(load1) // slang asks for A again
        assertEquals(listOf("V>$load1Url", "SHOW"), cleared())
        core.onViewerMessage("v2", loaded1Url) // real answer to the new load: must reach slang
        assertEquals(listOf("S>$loaded1Path"), cleared())
    }

    fun testQueuedNonLoadDroppedWhenViewerGoneBeforeNextViewer() {
        core.onSlangMessage(greeting)
        core.onSlangMessage(load1) // queued
        core.onViewerReady("v1") // drains the queue
        core.onViewerGone("v1")
        core.onSlangMessage(addItems) // no viewer, queue empty: dropped
        cleared()
        core.onViewerReady("v2")
        assertEquals(listOf("V>$greeting", "V>$load1Url"), cleared())
    }

    fun testSwallowMarkFromGoneViewerDoesNotLeakToNextViewer() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerGone("v1")
        core.onViewerReady("v2") // replays A, marks urlA
        core.onViewerGone("v2")
        core.onSlangMessage(load2) // no viewer: queued
        core.onViewerReady("v3") // sends greeting + B; the mark was already cleared by load2 (slang's new load)
        cleared()
        core.onViewerMessage("v3", loaded1Url) // must be forwarded, not swallowed
        assertEquals(listOf("S>$loaded1Path"), cleared())
    }

    fun testViewerReadyAfterGoneSwallowsReplayUrlOnlyOnce() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerGone("v1")
        core.onViewerReady("v2") // marks the replay url (swallowLoadedUrl)
        core.onViewerGone("v2")
        core.onViewerReady("v3") // fresh mark, not stacked
        cleared()
        core.onViewerMessage("v3", viewerGreeting)
        core.onViewerMessage("v3", loaded1Url) // swallowed once
        core.onViewerMessage("v3", loaded1Url) // forwarded
        assertEquals(listOf("S>$loaded1Path"), log.entries)
    }

    fun testExactOutgoingSequenceOfWholeSession() {
        core.onSlangMessage(greeting)
        core.onSlangMessage(load1)
        core.onSlangMessage(addItems)
        core.onViewerReady("v1")
        core.onViewerMessage("v1", viewerGreeting)
        core.onViewerMessage("v1", """{"type":"response","command":"ack"}""")
        core.onViewerMessage("v1", loaded1Url)
        assertEquals(
            listOf(
                "S>" + WcpJson.SYNTHETIC_GREETING,
                "SHOW",
                "V>$greeting",
                "V>$load1Url",
                "V>$addItems",
                "S>$loaded1Path",
            ),
            log.entries,
        )
    }
}
