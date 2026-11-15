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


    // ---- helpers for the hold-until-loaded model ----

    private val loaded2Url = """{"type":"event","event":"waveforms_loaded","source":"http://127.0.0.1:1/w/d/b.vcd"}"""
    private val loaded2Path = norm("""{"type":"event","event":"waveforms_loaded","source":"/d/b.vcd"}""")

    private fun cmd(n: Int) = """{"type":"command","command":"add_items","items":["n$n"],"recursive":false}"""

    // ---- 2. load ----

    fun testLoadWithoutViewerOnlyRequestsShowAndSendsNothing() {
        core.onSlangMessage(greeting)
        cleared()
        core.onSlangMessage(load1)
        assertEquals(listOf("SHOW"), cleared())
        assertEquals(0, core.heldCount)
        assertEquals(WcpBridgeCore.LastLoad("/d/a.vcd", "http://127.0.0.1:1/w/d/a.vcd"), core.lastLoad)
    }

    fun testLoadWithReadyViewerSendsRewrittenDirectlyAndRequestsShow() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        cleared()
        core.onSlangMessage(load1)
        assertEquals(listOf("V>$load1Url", "SHOW"), cleared())
        assertEquals(0, core.heldCount)
        assertEquals("/d/a.vcd", core.lastLoad?.path)
    }

    fun testSecondLoadWithoutViewerReplacesFirst() {
        core.onSlangMessage(greeting)
        core.onSlangMessage(load1)
        core.onSlangMessage(addItems)
        core.onSlangMessage(load2)
        assertEquals(0, core.heldCount)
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

    // ---- 3. hold until waveforms_loaded ----

    fun testCommandAfterLoadIsHeldUntilWaveformsLoaded() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        cleared()
        core.onSlangMessage(addItems)
        assertEquals(emptyList<String>(), log.entries)
        assertEquals(1, core.heldCount)
        core.onViewerMessage("v1", loaded1Url)
        assertEquals(listOf("V>$addItems", "S>$loaded1Path"), cleared())
        assertEquals(0, core.heldCount)
    }

    fun testHeldCommandsReleasedInOrderOneByOne() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onSlangMessage(cmd(1))
        core.onSlangMessage(cmd(2))
        core.onSlangMessage(cmd(3))
        assertEquals(3, core.heldCount)
        cleared()
        core.onViewerMessage("v1", loaded1Url)
        assertEquals(listOf("V>${cmd(1)}", "V>${cmd(2)}", "V>${cmd(3)}", "S>$loaded1Path"), cleared())
    }

    fun testCommandAfterReleaseGoesStraightThrough() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerMessage("v1", loaded1Url)
        cleared()
        core.onSlangMessage(addItems)
        assertEquals(listOf("V>$addItems"), cleared())
        assertEquals(0, core.heldCount)
    }

    fun testWaveformsLoadedWithOtherSourceDoesNotRelease() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onSlangMessage(addItems)
        cleared()
        core.onViewerMessage("v1", loaded2Url)
        assertEquals(listOf("S>$loaded2Path"), cleared())
        assertEquals(1, core.heldCount)
    }

    fun testSecondLoadWhileHeldDropsHeldAndOnlyReleasesSecondUrl() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onSlangMessage(cmd(1))
        core.onSlangMessage(load2)
        assertEquals(0, core.heldCount)
        core.onSlangMessage(cmd(2))
        cleared()
        core.onViewerMessage("v1", loaded1Url) // first URL: not released, forwarded
        assertEquals(listOf("S>$loaded1Path"), cleared())
        assertEquals(1, core.heldCount)
        core.onViewerMessage("v1", loaded2Url)
        assertEquals(listOf("V>${cmd(2)}", "S>$loaded2Path"), cleared())
    }

    fun testNoViewerLoadAndCommandsHeldUntilViewerLoads() {
        core.onSlangMessage(greeting)
        core.onSlangMessage(load1)
        core.onSlangMessage(cmd(1))
        core.onSlangMessage(cmd(2))
        assertEquals(2, core.heldCount)
        cleared()
        core.onViewerReady("v1")
        assertEquals(listOf("V>$greeting", "V>$load1Url"), cleared())
        assertEquals(2, core.heldCount)
        core.onViewerMessage("v1", loaded1Url)
        assertEquals(listOf("V>${cmd(1)}", "V>${cmd(2)}", "S>$loaded1Path"), cleared())
    }

    fun testReplayToNewViewerSendsRewrittenLoadWithExtraFieldsAndSwallowsEvent() {
        val loadExtra = """{"type":"command","command":"load","source":"/d/a.vcd","extra":"keep","n":1}"""
        val loadExtraUrl = norm("""{"type":"command","command":"load","source":"http://127.0.0.1:1/w/d/a.vcd","extra":"keep","n":1}""")
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(loadExtra)
        core.onViewerMessage("v1", loaded1Url) // confirmed
        core.onViewerGone("v1")
        cleared()
        core.onViewerReady("v2")
        assertEquals(listOf("V>$greeting", "V>$loadExtraUrl"), cleared())
        core.onSlangMessage(addItems) // before the replay's waveforms_loaded: held
        assertEquals(emptyList<String>(), log.entries)
        assertEquals(1, core.heldCount)
        core.onViewerMessage("v2", loaded1Url) // released, event swallowed
        assertEquals(listOf("V>$addItems"), cleared())
        core.onViewerMessage("v2", loaded1Url) // same viewer again: forwarded
        assertEquals(listOf("S>$loaded1Path"), cleared())
    }

    fun testViewerGoneUnconfirmedKeepsHeldAndHoldsNewCommands() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onSlangMessage(cmd(1))
        core.onViewerGone("v1")
        assertEquals(1, core.heldCount)
        core.onSlangMessage(cmd(2)) // no viewer, never confirmed: held
        assertEquals(2, core.heldCount)
        cleared()
        core.onViewerReady("v2")
        assertEquals(listOf("V>$greeting", "V>$load1Url"), cleared())
        core.onViewerMessage("v2", loaded1Url)
        assertEquals(listOf("V>${cmd(1)}", "V>${cmd(2)}", "S>$loaded1Path"), cleared())
    }

    fun testViewerGoneDuringReplayDropsHeldAndLaterCommands() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerMessage("v1", loaded1Url) // confirmed
        core.onViewerGone("v1")
        core.onViewerReady("v2") // replay in progress
        core.onSlangMessage(cmd(1)) // held
        assertEquals(1, core.heldCount)
        core.onViewerGone("v2")
        assertEquals(0, core.heldCount)
        core.onSlangMessage(cmd(2)) // no viewer, confirmed: dropped
        assertEquals(0, core.heldCount)
        cleared()
        core.onViewerReady("v3")
        assertEquals(listOf("V>$greeting", "V>$load1Url"), cleared())
        core.onViewerMessage("v3", loaded1Url) // swallowed
        assertEquals(emptyList<String>(), log.entries)
    }

    fun testHeldCapDropsNewestWithViewer() {
        val small = newCore(maxQueue = 3)
        small.onSlangMessage(greeting)
        small.onViewerReady("v1")
        small.onSlangMessage(load1)
        (1..5).forEach { small.onSlangMessage(cmd(it)) }
        assertEquals(3, small.heldCount)
        cleared()
        small.onViewerMessage("v1", loaded1Url)
        assertEquals(listOf("V>${cmd(1)}", "V>${cmd(2)}", "V>${cmd(3)}", "S>$loaded1Path"), cleared())
    }

    fun testHeldCapDropsNewestWithoutViewer() {
        val small = newCore(maxQueue = 3)
        small.onSlangMessage(greeting)
        small.onSlangMessage(load1)
        (1..5).forEach { small.onSlangMessage(cmd(it)) }
        assertEquals(3, small.heldCount)
        small.onViewerReady("v1")
        cleared()
        small.onViewerMessage("v1", loaded1Url)
        assertEquals(listOf("V>${cmd(1)}", "V>${cmd(2)}", "V>${cmd(3)}", "S>$loaded1Path"), cleared())
    }

    fun testDefaultHeldCapIs256() {
        core.onSlangMessage(greeting)
        core.onSlangMessage(load1)
        repeat(400) { core.onSlangMessage(addItems) }
        assertEquals(256, core.heldCount)
    }

    fun testNoWaveformsLoadedSendsNothingAndNewLoadClearsHeld() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onSlangMessage(cmd(1))
        cleared()
        core.onViewerMessage("v1", viewerGreeting)
        assertEquals(emptyList<String>(), log.entries)
        assertEquals(1, core.heldCount)
        core.onSlangMessage(load2)
        assertEquals(0, core.heldCount)
        assertEquals(listOf("V>$load2Url", "SHOW"), cleared())
    }

    fun testCommandsBeforeAnyLoadSentWithViewerElseDropped() {
        core.onSlangMessage(greeting)
        cleared()
        core.onSlangMessage(addItems)
        assertEquals(emptyList<String>(), log.entries)
        assertEquals(0, core.heldCount)
        core.onViewerReady("v1")
        assertEquals(listOf("V>$greeting"), cleared())
        core.onSlangMessage(addItems)
        assertEquals(listOf("V>$addItems"), cleared())
        assertEquals(0, core.heldCount)
    }

    fun testDisconnectWhileHeldNeverReleases() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onSlangMessage(addItems)
        core.onSlangDisconnected()
        cleared()
        core.onViewerMessage("v1", loaded1Url)
        assertEquals(emptyList<String>(), log.entries)
    }

    fun testStaleViewerWaveformsLoadedDoesNotRelease() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onViewerGone("v1")
        core.onSlangMessage(load1)
        core.onSlangMessage(addItems)
        core.onViewerReady("v2")
        cleared()
        core.onViewerMessage("v1", loaded1Url)
        assertEquals(emptyList<String>(), log.entries)
        assertEquals(1, core.heldCount)
    }

    fun testWaveformsLoadedWithoutStringSourceDoesNotRelease() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onSlangMessage(addItems)
        cleared()
        val noSource = """{"type":"event","event":"waveforms_loaded"}"""
        core.onViewerMessage("v1", noSource)
        assertEquals(listOf("S>$noSource"), cleared())
        val numSource = """{"type":"event","event":"waveforms_loaded","source":5}"""
        core.onViewerMessage("v1", numSource)
        assertEquals(listOf("S>$numSource"), cleared())
        assertEquals(1, core.heldCount)
    }

    fun testMalformedLoadWhileHeldLeavesHeldAndStillReleases() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onSlangMessage(addItems)
        cleared()
        val urlCalls = urlForCalls.size
        core.onSlangMessage("""{"type":"command","command":"load"}""")
        assertEquals(emptyList<String>(), log.entries)
        assertEquals(1, core.heldCount)
        assertEquals(urlCalls, urlForCalls.size)
        assertEquals(1, core.malformedCount)
        core.onViewerMessage("v1", loaded1Url)
        assertEquals(listOf("V>$addItems", "S>$loaded1Path"), cleared())
    }

    // ---- 4. viewer ready ----

    fun testViewerReadyForwardsGreetingThenLoad() {
        core.onSlangMessage(greeting)
        core.onSlangMessage(load1)
        cleared()
        core.onViewerReady("v1")
        assertEquals(listOf("V>$greeting", "V>$load1Url"), cleared())
    }

    fun testViewerReadyReplaysLastLoadToSecondViewer() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerGone("v1")
        cleared()
        core.onViewerReady("v2")
        assertEquals(listOf("V>$greeting", "V>$load1Url"), cleared())
    }

    fun testOtherCommandWithReadyViewerSentVerbatim() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        cleared()
        core.onSlangMessage(addItems)
        assertEquals(listOf("V>$addItems"), log.entries)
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
        core.onViewerMessage("v1", loaded1Url) // confirmed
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

    fun testNewLoadAfterReplayIsNotSwallowed() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerMessage("v1", loaded1Url) // confirmed
        core.onViewerGone("v1")
        core.onViewerReady("v2") // replay A
        cleared()
        core.onSlangMessage(load2)
        assertEquals(listOf("V>$load2Url", "SHOW"), cleared())
        core.onViewerMessage("v2", loaded2Url) // answer to the new load: confirmed false, must reach slang
        assertEquals(listOf("S>$loaded2Path"), cleared())
    }

    fun testUnconfirmedLoadReleasedByLaterViewerForwardsEventExactlyOnce() {
        core.onSlangMessage(greeting)
        core.onSlangMessage(load1)
        core.onViewerReady("v1")
        core.onViewerGone("v1")
        core.onViewerReady("v2")
        cleared()
        core.onViewerMessage("v2", loaded1Url)
        assertEquals(listOf("S>$loaded1Path"), cleared())
        core.onViewerMessage("v2", loaded1Url)
        assertEquals(listOf("S>$loaded1Path"), cleared())
    }

    fun testExactOutgoingSequenceOfWholeSession() {
        core.onSlangMessage(greeting)
        core.onSlangMessage(load1)
        core.onSlangMessage(addItems)
        core.onViewerReady("v1")
        core.onViewerMessage("v1", viewerGreeting)
        core.onViewerMessage("v1", """{"type":"response","command":"ack"}""")
        core.onViewerMessage("v1", loaded1Url)
        core.onSlangMessage(cmd(1))
        assertEquals(
            listOf(
                "S>" + WcpJson.SYNTHETIC_GREETING,
                "SHOW",
                "V>$greeting",
                "V>$load1Url",
                "V>$addItems",
                "S>$loaded1Path",
                "V>${cmd(1)}",
            ),
            log.entries,
        )
    }

    // ---- 9. fix round 1: gaps found by the cold read ----

    // F1 (guards `viewerLoaded = false` in the load branch; mutation M8)
    fun testLoadAfterLoadedWaveformHoldsCommandsForNewUrl() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerMessage("v1", loaded1Url) // viewerLoaded = true
        cleared()

        core.onSlangMessage(load2)
        core.onSlangMessage(addItems)
        assertEquals(listOf("V>$load2Url", "SHOW"), cleared())
        assertEquals(1, core.heldCount)

        core.onViewerMessage("v1", loaded2Url)
        assertEquals(listOf("V>$addItems", "S>$loaded2Path"), cleared())
        assertEquals(0, core.heldCount)
    }

    // F2 (guards `viewerLoaded = false` in onViewerReady; mutation M41)
    fun testNewViewerWithoutGoneHoldsCommandsUntilItLoads() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerMessage("v1", loaded1Url) // v1 loaded and confirmed
        cleared()

        core.onViewerReady("v2") // no gone for v1
        assertEquals(listOf("V>$greeting", "V>$load1Url"), cleared())
        core.onSlangMessage(addItems)
        assertEquals(emptyList<String>(), cleared())
        assertEquals(1, core.heldCount)

        core.onViewerMessage("v2", loaded1Url)
        assertEquals(listOf("V>$addItems"), cleared()) // replay event swallowed
        assertEquals(0, core.heldCount)
    }

    // F3 (guards the `source == last.url` match when confirmed; mutation M28)
    fun testConfirmedReplayWithMismatchedSourceDoesNotReleaseOrSwallow() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerMessage("v1", loaded1Url) // confirmed
        core.onViewerGone("v1")
        core.onViewerReady("v2")
        core.onSlangMessage(addItems) // held
        cleared()

        core.onViewerMessage("v2", loaded2Url) // not lastLoad's URL
        assertEquals(listOf("S>$loaded2Path"), cleared())
        assertEquals(1, core.heldCount)

        core.onViewerMessage("v2", loaded1Url)
        assertEquals(listOf("V>$addItems"), cleared()) // now released, event swallowed
        assertEquals(0, core.heldCount)
    }

    // F11a (guards the stale-gone early return; mutation M44)
    fun testStaleViewerGoneKeepsCurrentViewerLoaded() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerMessage("v1", loaded1Url)
        core.onViewerReady("v2")
        core.onViewerMessage("v2", loaded1Url) // v2 loaded (replay event swallowed)
        cleared()

        core.onViewerGone("v1") // stale
        core.onSlangMessage(addItems)
        assertEquals(listOf("V>$addItems"), cleared())
        assertEquals(0, core.heldCount)
    }

    // F11b (pins the accepted limit: same URL twice, slang sees both events)
    fun testSameUrlLoadedTwiceForwardsBothEventsToSlang() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onSlangMessage(load1)
        core.onSlangMessage(addItems)
        cleared()

        core.onViewerMessage("v1", loaded1Url)
        assertEquals(listOf("V>$addItems", "S>$loaded1Path"), cleared())
        core.onViewerMessage("v1", loaded1Url)
        assertEquals(listOf("S>$loaded1Path"), cleared())
    }

    // F8 (pins current behavior: replacing a viewer without gone keeps held)
    fun testViewerReplacedWithoutGoneKeepsHeldForNewViewer() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerMessage("v1", loaded1Url) // confirmed
        core.onViewerGone("v1")
        core.onViewerReady("v2")
        core.onSlangMessage(addItems) // held
        cleared()

        core.onViewerReady("v3") // no gone for v2
        assertEquals(listOf("V>$greeting", "V>$load1Url"), cleared())
        assertEquals(1, core.heldCount)

        core.onViewerMessage("v3", loaded1Url)
        assertEquals(listOf("V>$addItems"), cleared())
        assertEquals(0, core.heldCount)
    }

    // ---- 10. fix round 2 ----

    // R2-F2 (a stale gone must not clear held; mutation N1)
    fun testStaleViewerGoneKeepsHeldCommands() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerMessage("v1", loaded1Url) // confirmed
        cleared()

        core.onViewerReady("v2") // no gone for v1
        core.onSlangMessage(addItems)
        assertEquals(1, core.heldCount)

        core.onViewerGone("v1") // stale, arrives late
        assertEquals(1, core.heldCount)

        cleared()
        core.onViewerMessage("v2", loaded1Url)
        assertEquals(listOf("V>$addItems"), cleared()) // replay event swallowed
        assertEquals(0, core.heldCount)
    }

    // R2-F6 (same path loaded twice in sequence: the second load is held again)
    fun testSamePathReloadAfterConfirmedLoadHoldsCommandsAgain() {
        core.onSlangMessage(greeting)
        core.onViewerReady("v1")
        core.onSlangMessage(load1)
        core.onViewerMessage("v1", loaded1Url) // confirmed
        cleared()

        core.onSlangMessage(load1) // same path again
        core.onSlangMessage(addItems)
        assertEquals(listOf("V>$load1Url", "SHOW"), cleared())
        assertEquals(1, core.heldCount)

        core.onViewerMessage("v1", loaded1Url)
        assertEquals(listOf("V>$addItems", "S>$loaded1Path"), cleared()) // not swallowed
        assertEquals(0, core.heldCount)
    }
}
