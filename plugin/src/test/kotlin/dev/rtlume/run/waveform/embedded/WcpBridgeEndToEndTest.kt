package dev.rtlume.run.waveform.embedded

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import junit.framework.TestCase
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Main path of [WcpBridge]: real HTTP server, [FakeViewerPage] as page and shim, [FakeSlangWcpServer] as slang. */
class WcpBridgeEndToEndTest : TestCase() {

    private val greeting =
        """{"type":"greeting","version":"0","commands":["waveforms_loaded","goto_declaration","add_drivers","add_loads"]}"""

    private class RecHost : WcpBridge.Host {
        val shows = AtomicInteger()
        val notReady = AtomicInteger()
        val lost = CopyOnWriteArrayList<WcpTcpSession.CloseReason>()
        override fun requestShow() {
            shows.incrementAndGet()
        }

        override fun linkLost(reason: WcpTcpSession.CloseReason) {
            lost.add(reason)
        }

        override fun viewerNotReady() {
            notReady.incrementAndGet()
        }
    }

    private lateinit var tmp: Path
    private lateinit var http: RtlumeSurferHttpServer
    private lateinit var bridge: WcpBridge
    private lateinit var origin: String
    private lateinit var page: FakeViewerPage
    private val host = RecHost()
    private val fakes = ArrayList<FakeSlangWcpServer>()

    override fun setUp() {
        super.setUp()
        tmp = Files.createTempDirectory("rtlume-bridge")
        http = RtlumeSurferHttpServer()
        origin = http.ensureStarted()!!
        page = FakeViewerPage(origin)
        bridge = WcpBridge(
            http,
            WcpTcpSession.Timings(connectRetryMillis = 10, connectTimeoutMillis = 1_500, greetingTimeoutMillis = 3_000, writeGapMillis = 5),
        )
        bridge.host = host
    }

    override fun tearDown() {
        try {
            if (::bridge.isInitialized) bridge.dispose()
        } finally {
            try {
                if (::http.isInitialized) http.dispose()
            } finally {
                try {
                    fakes.forEach { it.close() }
                } finally {
                    try {
                        if (::tmp.isInitialized) EmbeddedTestSupport.deleteAndAssertGone(tmp)
                    } finally {
                        try {
                            if (::bridge.isInitialized) assertNoLeftoverThreads()
                        } finally {
                            super.tearDown()
                        }
                    }
                }
            }
        }
    }

    private fun assertNoLeftoverThreads() {
        val prefixes = listOf("RTLume WCP ", "RTLume Surfer HTTP", "fake-slang")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var alive: List<String>
        while (true) {
            alive = Thread.getAllStackTraces().keys.filter { t -> t.isAlive && prefixes.any { t.name.startsWith(it) } }.map { it.name }
            if (alive.isEmpty() || System.nanoTime() >= deadline) break
            Thread.sleep(20)
        }
        assertTrue("leftover threads: $alive", alive.isEmpty())
    }

    private fun listening() = FakeSlangWcpServer.listening().also { fakes.add(it) }

    private fun awaitState(expected: BridgeState, timeoutMillis: Long = 5_000) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (bridge.state != expected && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(expected, bridge.state)
    }

    private fun aliveThreads(match: (String) -> Boolean): List<String> =
        Thread.getAllStackTraces().keys.filter { it.isAlive && match(it.name) }.map { it.name }

    /** Waits (at most [timeoutMillis]) until no live thread name satisfies [match]; fails on timeout. */
    private fun awaitNoThread(timeoutMillis: Long = 5_000, match: (String) -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (aliveThreads(match).isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
        val alive = aliveThreads(match)
        if (alive.isNotEmpty()) fail("threads still alive: $alive")
    }

    private fun awaitCount(timeoutMillis: Long = 3_000, what: String, cond: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (!cond() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("timed out waiting for $what", cond())
    }

    /** prepareLaunch, attach, slang accepts and greets, bridge LINKED. */
    private fun linkUp(fake: FakeSlangWcpServer, greetingJson: String = greeting): BridgeLaunch {
        val launch = bridge.prepareLaunch()!!
        val (status, body) = page.attach(launch.attachUrl, launch.token, fake.port)
        assertEquals(200, status)
        assertEquals("embedded", body)
        assertTrue("slang did not accept", fake.awaitAccepted(3_000))
        fake.sendFrame(greetingJson)
        awaitState(BridgeState.LINKED)
        return BridgeLaunch(launch.token, launch.attachUrl)
    }

    private class BridgeLaunch(val token: String, val attachUrl: String)

    private fun loadJson(path: String): String =
        JsonObject().apply {
            addProperty("type", "command")
            addProperty("command", "load")
            addProperty("source", path)
        }.toString()

    private fun eventJson(name: String, source: String? = null): String =
        JsonObject().apply {
            addProperty("type", "event")
            addProperty("event", name)
            if (source != null) addProperty("source", source)
        }.toString()

    private fun sourceOf(json: String): String = JsonParser.parseString(json).asJsonObject.get("source").asString

    private fun waveFile(name: String = "波形 檔 1.vcd"): Path {
        val p = tmp.resolve(name)
        Files.write(p, "\$date today \$end\n\$enddefinitions \$end\n#0\n".toByteArray())
        return p
    }

    private fun expectedUrlRegex(name: String): Regex {
        val enc = URLEncoder.encode(name, Charsets.UTF_8).replace("+", "%20")
        return Regex(Regex.escape("$origin/w/") + "[0-9a-f]{32}/" + Regex.escape(enc))
    }

    // 1
    fun testLaunchTokenAndInitialState() {
        assertEquals(BridgeState.NONE, bridge.state)
        val launch = bridge.prepareLaunch()!!
        assertEquals("$origin/wcp/attach", launch.attachUrl)
        assertTrue(launch.token, Regex("[0-9a-f]{32}").matches(launch.token))
        assertEquals(BridgeState.ELIGIBLE, bridge.state)
    }

    // 2
    fun testAttachLinksAndSendsSyntheticGreeting() {
        val fake = listening()
        linkUp(fake)
        assertTrue(fake.awaitReceived(1, 2_000))
        assertEquals(WcpJson.SYNTHETIC_GREETING, fake.received()[0])
        assertEquals(BridgeState.LINKED, bridge.state)
    }

    // 3
    fun testAttachBeforeSlangListens() {
        val fake = FakeSlangWcpServer.delayed(300).also { fakes.add(it) }
        val launch = bridge.prepareLaunch()!!
        assertEquals("embedded", page.attach(launch.attachUrl, launch.token, fake.port).second)
        // The fake has not started listening yet (300 ms delay), so the bridge is still connecting.
        assertEquals(BridgeState.CONNECTING, bridge.state)
        assertTrue("slang did not accept", fake.awaitAccepted(3_000))
        fake.sendFrame(greeting)
        awaitState(BridgeState.LINKED)
        assertTrue(fake.awaitReceived(1, 2_000))
        assertEquals(WcpJson.SYNTHETIC_GREETING, fake.received()[0])
    }

    // 4
    fun testViewerReadyThenLoad() {
        val fake = listening()
        val file = waveFile()
        val v = bridge.openViewer()!!
        assertEquals("$origin/surfer/index.html#vt=${v.vt}", v.url)
        val after = page.ready(v.vt)
        linkUp(fake)
        fake.sendFrame(loadJson(file.toString()))
        val (msgs, _) = page.collect(v.vt, after, 2)
        assertEquals(2, msgs.size)
        assertEquals(greeting, msgs[0])
        val url = sourceOf(msgs[1])
        assertTrue(url, expectedUrlRegex(file.fileName.toString()).matches(url))
        val (status, bytes) = page.get(url)
        assertEquals(200, status)
        assertTrue(Files.readAllBytes(file).contentEquals(bytes))
        awaitCount(what = "requestShow") { host.shows.get() >= 1 }
        Thread.sleep(100)
        assertEquals(1, host.shows.get())
    }

    // 5
    fun testLoadBeforeViewerIsReplayed() {
        val fake = listening()
        val file = waveFile()
        linkUp(fake)
        fake.sendFrame(loadJson(file.toString()))
        awaitCount(what = "load processed (requestShow)") { host.shows.get() >= 1 }
        val v = bridge.openViewer()!!
        val after = page.ready(v.vt)
        val (msgs, _) = page.collect(v.vt, after, 2)
        assertEquals(2, msgs.size)
        assertEquals(greeting, msgs[0])
        val url = sourceOf(msgs[1])
        assertTrue(url, expectedUrlRegex(file.fileName.toString()).matches(url))
        assertEquals(200, page.get(url).first)
    }

    // 6
    fun testWaveformsLoadedIsRewrittenToPathAndEventsStaySeparate() {
        val fake = listening()
        val file = waveFile()
        val v = bridge.openViewer()!!
        val after = page.ready(v.vt)
        linkUp(fake)
        fake.sendFrame(loadJson(file.toString()))
        val (msgs, _) = page.collect(v.vt, after, 2)
        val url = sourceOf(msgs[1])
        assertEquals(204, page.up(v.vt, eventJson("waveforms_loaded", url)))
        assertTrue(fake.awaitReceived(2, 3_000))
        assertEquals(file.toString(), sourceOf(fake.received()[1]))
        val second = eventJson("cursor_moved")
        assertEquals(204, page.up(v.vt, second))
        assertTrue(fake.awaitReceived(3, 3_000))
        val got = fake.received()
        assertEquals(3, got.size)
        assertEquals(second, got[2])
    }

    // 7
    fun testResponseErrorAndGreetingAreNotForwarded() {
        val fake = listening()
        val v = bridge.openViewer()!!
        page.ready(v.vt)
        linkUp(fake)
        assertEquals(204, page.up(v.vt, """{"type":"response","id":1}"""))
        assertEquals(204, page.up(v.vt, """{"type":"error","message":"x"}"""))
        assertEquals(204, page.up(v.vt, greeting))
        val sentinel = eventJson("sentinel")
        assertEquals(204, page.up(v.vt, sentinel))
        assertTrue(fake.awaitReceived(2, 3_000))
        assertFalse("extra message reached slang", fake.awaitReceived(3, 300))
        assertEquals(listOf(WcpJson.SYNTHETIC_GREETING, sentinel), fake.received())
    }

    // 8
    fun testSlangClosesConnection() {
        val fake = listening()
        val file = waveFile()
        val v = bridge.openViewer()!!
        val after = page.ready(v.vt)
        val launched = linkUp(fake)
        fake.sendFrame(loadJson(file.toString()))
        val url = sourceOf(page.collect(v.vt, after, 2).first[1])
        assertEquals(200, page.get(url).first)
        fake.closeClient()
        awaitState(BridgeState.BROKEN)
        awaitCount(what = "linkLost") { host.lost.size >= 1 }
        Thread.sleep(200)
        assertEquals(listOf(WcpTcpSession.CloseReason.EOF), host.lost.toList())
        assertEquals(404, page.get(url).first)
        val (status, _) = page.attach("$origin/wcp/attach", launched.token, fake.port)
        assertEquals(403, status)
    }

    // 9
    fun testNoGreetingBreaksTheLink() {
        // Own bridge with a short greeting timeout; the shared one waits 3 s.
        bridge.dispose()
        bridge = WcpBridge(
            http,
            WcpTcpSession.Timings(connectRetryMillis = 10, connectTimeoutMillis = 1_500, greetingTimeoutMillis = 600, writeGapMillis = 5),
        )
        bridge.host = host
        val fake = listening()
        val launch = bridge.prepareLaunch()!!
        assertEquals("embedded", page.attach(launch.attachUrl, launch.token, fake.port).second)
        assertTrue(fake.awaitAccepted(3_000))
        awaitState(BridgeState.BROKEN)
        awaitCount(what = "linkLost") { host.lost.size >= 1 }
        assertEquals(listOf(WcpTcpSession.CloseReason.NO_GREETING), host.lost.toList())
    }

    // 10
    fun testUnreachablePortIsStuck() {
        val fake = FakeSlangWcpServer.neverListening().also { fakes.add(it) }
        val launch = bridge.prepareLaunch()!!
        assertEquals("embedded", page.attach(launch.attachUrl, launch.token, fake.port).second)
        awaitState(BridgeState.STUCK)
        awaitCount(what = "linkLost") { host.lost.size >= 1 }
        assertEquals(listOf(WcpTcpSession.CloseReason.CONNECT_FAILED), host.lost.toList())
    }

    // 11
    fun testSameTokenTwiceAnswersExternal() {
        val fake = listening()
        val fake2 = listening()
        val launch = bridge.prepareLaunch()!!
        assertEquals("embedded", page.attach(launch.attachUrl, launch.token, fake.port).second)
        assertTrue(fake.awaitAccepted(3_000))
        assertEquals(200 to "external", page.attach(launch.attachUrl, launch.token, fake2.port))
        // Main assertion: the bridge did not open a connection to the second slang.
        assertFalse("bridge connected to the second slang", fake2.awaitAccepted(300))
        // The first link is untouched.
        fake.sendFrame(greeting)
        awaitState(BridgeState.LINKED)
        assertTrue(fake.awaitReceived(1, 2_000))
        assertFalse(fake.awaitReceived(2, 200))
        assertTrue(host.lost.isEmpty())
    }

    // 12
    fun testViewerReloadReplaysGreetingAndLoad() {
        val fake = listening()
        val file = waveFile()
        val v = bridge.openViewer()!!
        val after = page.ready(v.vt)
        linkUp(fake)
        fake.sendFrame(loadJson(file.toString()))
        val (first, _) = page.collect(v.vt, after, 2)
        assertEquals(2, first.size)
        val after2 = page.ready(v.vt)
        val (again, _) = page.collect(v.vt, after2, 2)
        assertEquals(2, again.size)
        assertEquals(greeting, again[0])
        assertEquals(sourceOf(first[1]), sourceOf(again[1]))
    }

    // 13
    fun testRedactWaveTokens() {
        val a = "0123456789abcdef0123456789abcdef"
        val b = "fedcba9876543210fedcba9876543210"
        val out = formatViewerLog("load http://h/w/$a/x.vcd")
        assertFalse(out, out.contains(a))
        assertTrue(out, out.startsWith("WCP viewer log: "))
        assertTrue(out, out.contains("/w/<redacted>"))
        // Truncated: no trailing slash.
        assertFalse(redactWaveTokens("x /w/$a").contains(a))
        assertEquals("x /w/<redacted>", redactWaveTokens("x /w/$a"))
        // Adjacent tokens.
        val adj = redactWaveTokens("/w/$a/w/$b/")
        assertFalse(adj, adj.contains(a))
        assertFalse(adj, adj.contains(b))
        // 7 hex are kept, non-hex is kept.
        assertEquals("/w/abcdef0/", redactWaveTokens("/w/abcdef0/"))
        assertEquals("/w/zzzzzzzzzzzz/", redactWaveTokens("/w/zzzzzzzzzzzz/"))
        // Lower bound (exactly 8 hex) and truncation inside a token.
        assertEquals("/w/<redacted>", redactWaveTokens("/w/" + "a".repeat(8)))
        assertEquals("/w/<redacted> tail", redactWaveTokens("/w/" + a.take(12) + " tail"))
    }

    // 14
    fun testToStringDoesNotLeakSecrets() {
        val launch = bridge.prepareLaunch()!!
        val v = bridge.openViewer()!!
        val ls = launch.toString()
        assertFalse(ls, ls.contains(launch.token))
        val vs = v.toString()
        assertFalse(vs, vs.contains(v.vt))
        assertTrue(vs, vs.startsWith("ViewerPage"))
    }

    private class BlockingHost : WcpBridge.Host {
        val shows = AtomicInteger()
        val lost = CopyOnWriteArrayList<WcpTcpSession.CloseReason>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        override fun requestShow() {
            shows.incrementAndGet()
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }

        override fun linkLost(reason: WcpTcpSession.CloseReason) {
            lost.add(reason)
        }
    }

    /** Parks the serial thread inside the host, queues an EOF behind it, disposes, then releases. */
    private fun lateTransitionAfterDispose(extraLoads: Int) {
        val fake = listening()
        val blocking = BlockingHost()
        bridge.host = blocking
        try {
            val v = bridge.openViewer()!!
            page.ready(v.vt)
            linkUp(fake)
            fake.sendFrame(loadJson(waveFile().toString()))
            assertTrue("requestShow not entered", blocking.entered.await(5, TimeUnit.SECONDS))
            repeat(extraLoads) { fake.sendFrame(loadJson(waveFile("extra$it.vcd").toString())) }
            fake.closeClient()
            // Reader thread gone: onClosed(EOF) and every earlier onMessage are already queued on the serial thread.
            awaitNoThread { it == "RTLume WCP reader" }
            bridge.dispose()
            assertEquals(BridgeState.NONE, bridge.state)
        } finally {
            blocking.release.countDown()
        }
        // Serial worker gone after shutdown(): every late task has run.
        awaitNoThread { it == "RTLume WCP bridge" }
        assertEquals(BridgeState.NONE, bridge.state)
        assertTrue("linkLost after dispose: ${blocking.lost}", blocking.lost.isEmpty())
        assertEquals(1, blocking.shows.get())
    }

    // 15b
    fun testLateTransitionAfterDisposeIsIgnored() = lateTransitionAfterDispose(0)

    // 15c: every load calls requestShow, so a second queued load must not reach the host after dispose.
    fun testQueuedLoadAfterDisposeDoesNotShow() = lateTransitionAfterDispose(1)

    // 17
    fun testViewerLogGoesThroughRedaction() {
        val v = bridge.openViewer()!!
        val got = CopyOnWriteArrayList<String>()
        val seen = CountDownLatch(1)
        bridge.logSink = { got.add(it); seen.countDown() }
        val a = "0123456789abcdef0123456789abcdef"
        assertEquals(204, page.log(v.vt, "x http://h/w/$a/y"))
        assertTrue("no log line", seen.await(5, TimeUnit.SECONDS))
        val out = got[0]
        assertFalse(out, out.contains(a))
        assertTrue(out, out.contains("/w/<redacted>"))
        assertTrue(out, out.startsWith("WCP viewer log: "))
    }

    // 15
    fun testDisposeAfterLinkedSetsStateNone() {
        val fake = listening()
        linkUp(fake)
        bridge.dispose()
        assertEquals(1, bridge.threadsCreated.get())
        assertEquals(BridgeState.NONE, bridge.state)
        Thread.sleep(300)
        assertEquals(BridgeState.NONE, bridge.state)
        assertTrue(host.lost.isEmpty())
    }

    // 16
    fun testDisposeWithoutLaunchCreatesNoThread() {
        bridge.dispose()
        assertEquals(0, bridge.threadsCreated.get())
    }

    // ---- B3b-2: lifecycle ----

    private val greeting2 = """{"type":"greeting","version":"0","commands":["goto_declaration"]}"""

    private class ThrowingHost : WcpBridge.Host {
        val shows = AtomicInteger()
        val lost = CopyOnWriteArrayList<WcpTcpSession.CloseReason>()
        override fun requestShow() {
            shows.incrementAndGet()
            throw IllegalStateException("boom requestShow")
        }

        override fun linkLost(reason: WcpTcpSession.CloseReason) {
            lost.add(reason)
            throw IllegalStateException("boom linkLost")
        }
    }

    // B3b-2 #13
    fun testSecondPrepareLaunchRevokesFirstToken() {
        val fake = listening()
        val l1 = bridge.prepareLaunch()!!
        val l2 = bridge.prepareLaunch()!!
        assertFalse(l1.token == l2.token)
        assertEquals(403, page.attach(l1.attachUrl, l1.token, fake.port).first)
        assertEquals(200 to "embedded", page.attach(l2.attachUrl, l2.token, fake.port))
        assertTrue("slang did not accept", fake.awaitAccepted(3_000))
    }

    // B3b-2 #14
    fun testRelaunchAfterBrokenReachesReadyViewer() {
        val fake1 = listening()
        val fake2 = listening()
        val v = bridge.openViewer()!!
        val after = page.ready(v.vt)
        linkUp(fake1)
        val (first, next) = page.collect(v.vt, after, 1)
        assertEquals(listOf(greeting), first)
        fake1.closeClient()
        awaitState(BridgeState.BROKEN)
        val launch = bridge.prepareLaunch()!!
        assertEquals(BridgeState.ELIGIBLE, bridge.state)
        assertEquals(200 to "embedded", page.attach(launch.attachUrl, launch.token, fake2.port))
        assertTrue("slang 2 did not accept", fake2.awaitAccepted(3_000))
        fake2.sendFrame(greeting2)
        awaitState(BridgeState.LINKED)
        val (second, _) = page.collect(v.vt, next, 1)
        assertEquals(listOf(greeting2), second)
        assertEquals(listOf(WcpTcpSession.CloseReason.EOF), host.lost.toList())
    }

    // B3b-2 #15
    fun testOldLaunchEndingDoesNotTouchNewLaunchState() {
        val fake1 = listening()
        val fake2 = listening()
        val file = waveFile()
        val v = bridge.openViewer()!!
        val after = page.ready(v.vt)
        linkUp(fake1)
        fake1.sendFrame(loadJson(file.toString()))
        val url = sourceOf(page.collect(v.vt, after, 2).first[1])
        assertEquals(200, page.get(url).first)
        val launch2 = bridge.prepareLaunch()!!
        assertEquals(BridgeState.ELIGIBLE, bridge.state)
        fake1.closeClient()
        awaitCount(what = "old wave url released") { page.get(url).first == 404 }
        // The release is step 2 of onClosed; give steps 3 to 5 time to (wrongly) run before looking.
        // Best-effort wait: its failure direction is a false green (state half). The linkLost half is guarded
        // deterministically by the assertion after the new launch reaches LINKED below.
        Thread.sleep(300)
        assertEquals(BridgeState.ELIGIBLE, bridge.state)
        assertTrue("linkLost for an old launch: ${host.lost}", host.lost.isEmpty())
        // Barrier: the new launch still links, and the old close never reported.
        assertEquals(200 to "embedded", page.attach(launch2.attachUrl, launch2.token, fake2.port))
        assertTrue(fake2.awaitAccepted(3_000))
        fake2.sendFrame(greeting2)
        awaitState(BridgeState.LINKED)
        assertTrue("linkLost for an old launch: ${host.lost}", host.lost.isEmpty())
    }

    // B3b-2 #16
    fun testCloseViewerKeepsWaveFileAndReplaysToNewViewer() {
        val fake = listening()
        val file = waveFile()
        val v = bridge.openViewer()!!
        val after = page.ready(v.vt)
        linkUp(fake)
        fake.sendFrame(loadJson(file.toString()))
        val (msgs, next) = page.collect(v.vt, after, 2)
        val url = sourceOf(msgs[1])
        bridge.closeViewer(v.vt)
        assertEquals(200, page.get(url).first)
        assertEquals(404, page.poll(v.vt, next).status)
        val v2 = bridge.openViewer()!!
        val after2 = page.ready(v2.vt)
        val (again, _) = page.collect(v2.vt, after2, 2)
        assertEquals(2, again.size)
        assertEquals(greeting, again[0])
        assertEquals(url, sourceOf(again[1]))
        assertEquals(200, page.get(url).first)
    }

    // B3b-2 #17
    fun testSecondOpenViewerRetiresTheFirst() {
        val fake = listening()
        val v1 = bridge.openViewer()!!
        val v2 = bridge.openViewer()!!
        assertFalse(v1.vt == v2.vt)
        assertEquals(404, page.poll(v1.vt, 0).status)
        val after = page.ready(v2.vt)
        linkUp(fake)
        assertEquals(listOf(greeting), page.collect(v2.vt, after, 1).first)
    }

    // B3b-2 #18
    fun testUpBeforeReadyIsDropped() {
        val fake = listening()
        val v = bridge.openViewer()!!
        linkUp(fake)
        assertEquals(204, page.up(v.vt, eventJson("early")))
        val after = page.ready(v.vt)
        assertEquals(listOf(greeting), page.collect(v.vt, after, 1).first)
        val sentinel = eventJson("sentinel")
        assertEquals(204, page.up(v.vt, sentinel))
        assertTrue(fake.awaitReceived(2, 3_000))
        assertFalse("extra message reached slang", fake.awaitReceived(3, 300))
        assertEquals(listOf(WcpJson.SYNTHETIC_GREETING, sentinel), fake.received())
    }

    // B3b-2 #19
    fun testThrowingHostDoesNotBreakTheBridge() {
        val th = ThrowingHost()
        bridge.host = th
        val fake = listening()
        val v = bridge.openViewer()!!
        val after = page.ready(v.vt)
        linkUp(fake)
        fake.sendFrame(loadJson(waveFile("t1.vcd").toString()))
        val (first, next) = page.collect(v.vt, after, 2)
        assertEquals(2, first.size)
        awaitCount(what = "requestShow") { th.shows.get() >= 1 }
        // The next message still goes through after the host threw.
        fake.sendFrame(loadJson(waveFile("t2.vcd").toString()))
        val (second, _) = page.collect(v.vt, next, 1)
        assertEquals(1, second.size)
        assertTrue(second[0], sourceOf(second[0]).contains("t2.vcd"))
        // The host is still called after it threw, and the bridge thread was not replaced.
        awaitCount(what = "second requestShow") { th.shows.get() >= 2 }
        assertEquals(BridgeState.LINKED, bridge.state)
        fake.closeClient()
        awaitState(BridgeState.BROKEN)
        awaitCount(what = "linkLost") { th.lost.size >= 1 }
        assertEquals(listOf(WcpTcpSession.CloseReason.EOF), th.lost.toList())
        assertEquals(1, bridge.threadsCreated.get())
    }

    // B3b-2 #19b
    fun testNullHostIsTolerated() {
        bridge.host = null
        val fake = listening()
        val v = bridge.openViewer()!!
        val after = page.ready(v.vt)
        linkUp(fake)
        fake.sendFrame(loadJson(waveFile().toString()))
        assertEquals(2, page.collect(v.vt, after, 2).first.size)
        fake.closeClient()
        awaitState(BridgeState.BROKEN)
    }

    // B3b-2 #20
    fun testDisposeClosesEverything() {
        val fake = listening()
        val file = waveFile()
        val v = bridge.openViewer()!!
        val after = page.ready(v.vt)
        linkUp(fake)
        fake.sendFrame(loadJson(file.toString()))
        val (msgs, next) = page.collect(v.vt, after, 2)
        val url = sourceOf(msgs[1])
        assertEquals(200, page.get(url).first)
        val pending = bridge.prepareLaunch()!!
        bridge.dispose()
        assertEquals(BridgeState.NONE, bridge.state)
        assertTrue("slang did not see the close", fake.awaitPeerClosed(5_000))
        assertEquals(403, page.attach(pending.attachUrl, pending.token, fake.port).first)
        assertEquals(404, page.poll(v.vt, next).status)
        awaitCount(timeoutMillis = 5_000, what = "wave url released") { page.get(url).first == 404 }
        awaitNoThread { it.startsWith("RTLume WCP ") }
        // With the extra pending launch, session 1 is no longer the latest, so this assertion does not go through the
        // `!disposed` guards. The one in setPhase is held by testDisposeAfterLinkedSetsStateNone, the one in onClosed
        // by the two late-transition tests.
        assertTrue("linkLost after dispose: ${host.lost}", host.lost.isEmpty())
        assertNull(bridge.prepareLaunch())
        assertNull(bridge.openViewer())
        assertEquals(origin, http.ensureStarted())
        bridge.dispose()
        assertEquals(BridgeState.NONE, bridge.state)
        assertTrue(host.lost.isEmpty())
    }

    // B3b-2 #21
    fun testHttpDisposedFirst() {
        http.dispose()
        assertNull(bridge.prepareLaunch())
        assertNull(bridge.openViewer())
        assertEquals(BridgeState.NONE, bridge.state)
        bridge.dispose()
        assertEquals(BridgeState.NONE, bridge.state)
    }

    // B3b-2 #22
    fun testOpenViewerWhenChannelsAreFull() {
        val quiet = object : ViewerChannel.Listener {
            override fun onReady(vt: String) {}
            override fun onMessage(vt: String, json: String) {}
            override fun onLog(vt: String, text: String) {}
        }
        repeat(ViewerChannelRegistry.MAX_CHANNELS) { assertNotNull("channel $it", http.channels.open(quiet)) }
        assertNull(bridge.openViewer())
    }

    // B3b-2 #23 (only what testRedactWaveTokens does not cover: upper case, non-adjacent pair, surrounding text)
    fun testRedactWaveTokensUpperCaseAndSurroundingText() {
        val a = "0123456789abcdef0123456789abcdef"
        val b = "fedcba9876543210fedcba9876543210"
        assertEquals("/w/ABCDEF0123456789/", redactWaveTokens("/w/ABCDEF0123456789/"))
        assertEquals("/w/<redacted>ABCD", redactWaveTokens("/w/abcdef01ABCD"))
        assertEquals(
            "a /w/<redacted>/x.vcd and /w/<redacted>/y z.vcd end",
            redactWaveTokens("a /w/$a/x.vcd and /w/$b/y z.vcd end"),
        )
    }

    // B3b-2 #24
    fun testViewerLogPostDoesNotBreakTheBridge() {
        val fake = listening()
        val v = bridge.openViewer()!!
        val after = page.ready(v.vt)
        assertEquals(204, page.log(v.vt, "console: hello"))
        linkUp(fake)
        assertEquals(listOf(greeting), page.collect(v.vt, after, 1).first)
        assertEquals(BridgeState.LINKED, bridge.state)
    }

    // B3b-2 #26
    fun testStaleSessionLoadDoesNotReachViewer() {
        val fake1 = listening()
        val fake2 = listening()
        val f1 = waveFile("old1.vcd")
        val f2 = waveFile("new2.vcd")
        val v = bridge.openViewer()!!
        val after = page.ready(v.vt)
        linkUp(fake1)
        linkUp(fake2, greeting2)
        // The bridge leaves launch 1's connection open, so slang 1 can still talk.
        fake1.sendFrame(loadJson(f1.toString()))
        // Known limitation (see PLAN): the stale session's load registers a token in WaveFileRegistry that nobody
        // knows about; it is released only when the old connection ends or the bridge is disposed. That is not
        // observable from the black box, so there is deliberately no "URL not retrievable" assertion here.
        // Deterministic barrier: messages of one reader thread are FIFO on the bridge thread, so once slang 1 sees the
        // synthetic greeting answering this second greeting, the earlier load task (viewer.send + requestShow) is done.
        // This relies on a stale session's messages still being processed; if that ever changes, replace the barrier.
        fake1.sendFrame(greeting)
        assertTrue("barrier greeting not answered", fake1.awaitReceived(2, 3_000)) // linkUp's one + this one
        assertEquals(0, host.shows.get())
        // Barrier on the live session: its load reaches the viewer, in order after anything the stale one produced.
        fake2.sendFrame(loadJson(f2.toString()))
        val (msgs, _) = page.collect(v.vt, after, 3)
        assertEquals(3, msgs.size)
        assertEquals(greeting, msgs[0])
        assertEquals(greeting2, msgs[1])
        val url = sourceOf(msgs[2])
        assertTrue(url, expectedUrlRegex("new2.vcd").matches(url))
        awaitCount(what = "requestShow") { host.shows.get() >= 1 }
        assertEquals(1, host.shows.get())
    }

    // ---- M32 C1c: clearLaunch ----

    // L1
    fun testClearLaunchRevokesUnattachedToken() {
        val fake = listening()
        val launch = bridge.prepareLaunch()!!
        assertEquals(BridgeState.ELIGIBLE, bridge.state)
        bridge.clearLaunch()
        assertEquals(BridgeState.NONE, bridge.state)
        assertEquals(403, page.attach(launch.attachUrl, launch.token, fake.port).first)
        assertFalse("slang got a connection", fake.awaitAccepted(300))
    }

    // L2
    fun testClearLaunchAfterLinkedLeavesOldSessionSilent() {
        val fake = listening()
        val old = linkUp(fake)
        bridge.clearLaunch()
        assertEquals(BridgeState.NONE, bridge.state)
        val oldUrl = old.attachUrl
        // Premise of the barrier below: before the peer closes, the old token is still registered (200, not 403).
        assertEquals(200 to "external", page.attach(oldUrl, old.token, fake.port))
        fake.closeClient()
        // Barrier: the old token is unregistered in onClosed (step 3); 403 means the close handling has run.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (page.attach(oldUrl, old.token, fake.port).first != 403) {
            if (System.nanoTime() >= deadline) fail("old token still accepted 5 s after the peer closed")
            Thread.sleep(20)
        }
        assertEquals(BridgeState.NONE, bridge.state)
        assertTrue(host.lost.isEmpty())
    }

    // L5 (K5): a LINKED session from a cleared launch stays in `live`, so dispose() closes its TCP.
    fun testClearLaunchKeepsLinkedSessionForDispose() {
        val fake = listening()
        linkUp(fake)
        bridge.clearLaunch()
        bridge.dispose()
        assertTrue("old session's TCP was not closed by dispose", fake.awaitPeerClosed(3_000))
    }

    // L5 (CONNECTING variant): a CONNECTING session from a cleared launch is also closed by dispose().
    fun testClearLaunchKeepsConnectingSessionForDispose() {
        val fake = listening()
        val launch = bridge.prepareLaunch()!!
        assertEquals("embedded", page.attach(launch.attachUrl, launch.token, fake.port).second)
        assertTrue("slang did not accept", fake.awaitAccepted(3_000))
        assertEquals(BridgeState.CONNECTING, bridge.state)
        bridge.clearLaunch()
        bridge.dispose()
        // Window must stay shorter than the bridge's greeting timeout (greetingTimeoutMillis = 3_000); otherwise the
        // session closing itself with NO_GREETING would also make this pass.
        assertTrue("connecting session's TCP was not closed by dispose", fake.awaitPeerClosed(1_000))
    }

    // L3
    fun testPrepareLaunchAfterClearLaunchWorks() {
        val fake = listening()
        val first = bridge.prepareLaunch()!!
        bridge.clearLaunch()
        val second = bridge.prepareLaunch()!!
        assertEquals(BridgeState.ELIGIBLE, bridge.state)
        assertFalse(first.token == second.token)
        assertEquals(200 to "embedded", page.attach(second.attachUrl, second.token, fake.port))
        assertTrue("slang did not accept", fake.awaitAccepted(3_000))
    }

    // L4
    fun testClearLaunchIsIdempotentAndNeverThrows() {
        bridge.clearLaunch()
        bridge.clearLaunch()
        assertEquals(BridgeState.NONE, bridge.state)
        assertEquals(0, bridge.threadsCreated.get())
        bridge.prepareLaunch()!!
        bridge.clearLaunch()
        bridge.clearLaunch()
        assertEquals(BridgeState.NONE, bridge.state)
        assertEquals(0, bridge.threadsCreated.get())
        bridge.dispose()
        bridge.clearLaunch()
        assertEquals(BridgeState.NONE, bridge.state)
        assertEquals(0, bridge.threadsCreated.get())
    }

    /** Replaces the shared bridge (30 s ready timeout) with one that times out after [timeoutMillis]. */
    private fun shortReadyBridge(timeoutMillis: Long = 300) {
        bridge.dispose()
        bridge = WcpBridge(
            http,
            WcpTcpSession.Timings(connectRetryMillis = 10, connectTimeoutMillis = 1_500, greetingTimeoutMillis = 3_000, writeGapMillis = 5),
            readyTimeoutMillis = timeoutMillis,
        )
        bridge.host = host
    }

    // R1
    fun testReadyTimeoutFiresExactlyOnceWithoutViewer() {
        shortReadyBridge()
        val fake = listening()
        linkUp(fake)
        fake.sendFrame(loadJson(waveFile().toString()))
        awaitCount(timeoutMillis = 3_000, what = "viewerNotReady") { host.notReady.get() >= 1 }
        Thread.sleep(400)
        assertEquals(1, host.notReady.get())
    }

    // R2
    fun testReadyViewerBeforeLoadNeverTimesOut() {
        shortReadyBridge()
        val fake = listening()
        val v = bridge.openViewer()!!
        page.ready(v.vt)
        linkUp(fake)
        fake.sendFrame(loadJson(waveFile().toString()))
        awaitCount(what = "requestShow") { host.shows.get() >= 1 }
        Thread.sleep(600)
        assertEquals(0, host.notReady.get())
        assertEquals(1, host.shows.get())
    }

    // R3
    fun testReadyArrivingBeforeTimeoutCancelsIt() {
        shortReadyBridge(timeoutMillis = 800)
        val fake = listening()
        linkUp(fake)
        fake.sendFrame(loadJson(waveFile().toString()))
        awaitCount(what = "requestShow") { host.shows.get() >= 1 }
        val v = bridge.openViewer()!!
        page.ready(v.vt)
        Thread.sleep(1_600)
        assertEquals(0, host.notReady.get())
    }

    // R4
    fun testTwoLoadsInOneWindowTimeOutOnce() {
        shortReadyBridge(timeoutMillis = 800)
        val fake = listening()
        linkUp(fake)
        fake.sendFrame(loadJson(waveFile("a.vcd").toString()))
        fake.sendFrame(loadJson(waveFile("b.vcd").toString()))
        awaitCount(what = "both requestShow") { host.shows.get() >= 2 }
        awaitCount(timeoutMillis = 3_000, what = "viewerNotReady") { host.notReady.get() >= 1 }
        Thread.sleep(1_000)
        assertEquals(1, host.notReady.get())
    }

    // R5
    fun testLoadAfterTimeoutArmsAgain() {
        shortReadyBridge()
        val fake = listening()
        linkUp(fake)
        fake.sendFrame(loadJson(waveFile("a.vcd").toString()))
        awaitCount(timeoutMillis = 3_000, what = "first viewerNotReady") { host.notReady.get() >= 1 }
        fake.sendFrame(loadJson(waveFile("b.vcd").toString()))
        awaitCount(timeoutMillis = 3_000, what = "second viewerNotReady") { host.notReady.get() >= 2 }
        Thread.sleep(400)
        assertEquals(2, host.notReady.get())
    }

    // R6: only guards that after dispose the sequencing thread ends without waiting for the delayed task.
    fun testDisposeWhileTimeoutPendingNeverFiresAndThreadEnds() {
        // Longer than the awaitNoThread bound: without setExecuteExistingDelayedTasksAfterShutdownPolicy(false) the thread outlives it.
        shortReadyBridge(timeoutMillis = 10_000)
        val fake = listening()
        linkUp(fake)
        fake.sendFrame(loadJson(waveFile().toString()))
        awaitCount(what = "requestShow") { host.shows.get() >= 1 }
        bridge.dispose()
        awaitNoThread(timeoutMillis = 2_000) { it == "RTLume WCP bridge" }
    }

    // R7
    fun testHostReadAtFireTimeNotAtArmTime() {
        shortReadyBridge(timeoutMillis = 300)
        bridge.host = null
        val fake = listening()
        linkUp(fake)
        fake.sendFrame(loadJson(waveFile().toString()))
        Thread.sleep(900) // timeout elapsed with a null host
        bridge.host = host
        Thread.sleep(900)
        assertEquals(0, host.notReady.get())
        assertEquals(0, host.shows.get())
    }

    // R7b: counterpart of R7, the host is installed before the timeout fires.
    fun testHostInstalledBeforeTimeoutIsUsed() {
        shortReadyBridge(timeoutMillis = 1_200)
        bridge.host = null
        val fake = listening()
        linkUp(fake)
        fake.sendFrame(loadJson(waveFile().toString()))
        Thread.sleep(200)
        bridge.host = host
        awaitCount(timeoutMillis = 4_000, what = "viewerNotReady") { host.notReady.get() >= 1 }
        assertEquals(1, host.notReady.get())
    }

    // R8: session X's timer must not stop session Y (attached later) from arming its own.
    fun testNewSessionLoadArmsItsOwnTimerAfterOldSessionTimer() {
        shortReadyBridge(timeoutMillis = 2_000)
        val fake1 = listening()
        val fake2 = listening()
        linkUp(fake1)
        fake1.sendFrame(loadJson(waveFile("a.vcd").toString()))
        awaitCount(what = "requestShow of X") { host.shows.get() >= 1 }
        val launch = bridge.prepareLaunch()!!
        assertEquals(200 to "embedded", page.attach(launch.attachUrl, launch.token, fake2.port))
        assertTrue("slang 2 did not accept", fake2.awaitAccepted(3_000))
        fake2.sendFrame(greeting2)
        awaitState(BridgeState.LINKED)
        fake2.sendFrame(loadJson(waveFile("b.vcd").toString()))
        assertEquals("precondition: X's timer must not have fired yet", 0, host.notReady.get())
        awaitCount(what = "requestShow of Y") { host.shows.get() >= 2 }
        awaitCount(timeoutMillis = 6_000, what = "viewerNotReady of Y") { host.notReady.get() >= 1 }
        Thread.sleep(400)
        assertEquals(1, host.notReady.get())
    }

    // R9: ready cancels the timer and clears it, so a load after the viewer retired arms again.
    fun testReadyThenRetireThenLoadArmsAgain() {
        shortReadyBridge(timeoutMillis = 500)
        val fake = listening()
        linkUp(fake)
        fake.sendFrame(loadJson(waveFile("a.vcd").toString()))
        awaitCount(what = "first requestShow") { host.shows.get() >= 1 }
        val v = bridge.openViewer()!!
        val after = page.ready(v.vt)
        // Barrier: greeting plus replayed load mean onReady's task has run, so the timer is already cancelled.
        page.collect(v.vt, after, 2)
        bridge.closeViewer(v.vt)
        Thread.sleep(1_000)
        assertEquals(0, host.notReady.get())
        fake.sendFrame(loadJson(waveFile("b.vcd").toString()))
        awaitCount(timeoutMillis = 3_000, what = "viewerNotReady after retire") { host.notReady.get() >= 1 }
        Thread.sleep(400)
        assertEquals(1, host.notReady.get())
    }
}
