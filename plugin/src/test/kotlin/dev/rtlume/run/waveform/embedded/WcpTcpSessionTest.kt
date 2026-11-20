package dev.rtlume.run.waveform.embedded

import dev.rtlume.run.waveform.embedded.WcpTcpSession.CloseReason
import dev.rtlume.run.waveform.embedded.WcpTcpSession.Timings
import junit.framework.TestCase
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WcpTcpSessionTest : TestCase() {

    private class Rec : WcpTcpSession.Events {
        /** onMessage and onClosed in one list, so order can be asserted. */
        val events = CopyOnWriteArrayList<Any>()
        val closedThreads = CopyOnWriteArrayList<String>()
        @Volatile var closedAtNanos = 0L
        @Volatile var closedInterrupted: Boolean? = null

        @Volatile var failOn: String? = null
        @Volatile var failOnClosed = false

        val messages: List<String> get() = events.filterIsInstance<String>()
        val closed: List<CloseReason> get() = events.filterIsInstance<CloseReason>()

        override fun onMessage(json: String) {
            events.add(json)
            if (json == failOn) throw IllegalStateException("boom")
        }

        override fun onClosed(reason: CloseReason) {
            closedAtNanos = System.nanoTime()
            closedThreads.add(Thread.currentThread().name)
            closedInterrupted = Thread.currentThread().isInterrupted
            events.add(reason)
            if (failOnClosed) throw IllegalStateException("boom in onClosed")
        }

        /** onClosed fired exactly once and nothing came after it. */
        fun assertClosedLastOnce() {
            assertEquals(1, closed.size)
            assertTrue("events=$events", events.last() is CloseReason)
        }
    }

    private val sessions = CopyOnWriteArrayList<WcpTcpSession>()
    private val servers = CopyOnWriteArrayList<FakeSlangWcpServer>()
    private val pauses = CopyOnWriteArrayList<Long>()

    private fun fakeThreads() = Thread.getAllStackTraces().keys.filter {
        it.isAlive && (it.name.startsWith("RTLume WCP ") || it.name.startsWith("fake-slang"))
    }

    override fun tearDown() {
        try {
            sessions.forEach { it.close() }
            servers.forEach { it.close() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (fakeThreads().isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(50)
            assertEquals(emptyList<String>(), fakeThreads().map { it.name })
        } finally {
            super.tearDown()
        }
    }

    private fun listening() = FakeSlangWcpServer.listening().also { servers.add(it) }

    private fun session(
        server: FakeSlangWcpServer,
        rec: Rec,
        timings: Timings = Timings(connectTimeoutMillis = 2_000, greetingTimeoutMillis = 5_000),
        maxMessageBytes: Int = WcpFrameDecoder.DEFAULT_MAX_MESSAGE_BYTES,
        maxWriteQueue: Int = 1024,
        pause: (Long) -> Unit = { pauses.add(it) },
    ): WcpTcpSession =
        WcpTcpSession(server.port, rec, timings, maxMessageBytes, maxWriteQueue, pause).also { sessions.add(it) }

    private fun awaitTrue(what: String, timeoutMillis: Long = 3_000, cond: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (!cond()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for $what")
            Thread.sleep(20)
        }
    }

    private fun connected(server: FakeSlangWcpServer, s: WcpTcpSession) {
        s.start()
        assertTrue(server.awaitAccepted(3_000))
    }

    // 1
    fun testReceivesFramesInOrderAndReassembles() {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec)
        connected(server, s)
        server.sendFrame("a")
        awaitTrue("first") { rec.messages.size == 1 }
        server.sendRaw("b\u0000c\u0000d\u0000".toByteArray())
        awaitTrue("three") { rec.messages.size == 4 }
        assertEquals(listOf("a", "b", "c", "d"), rec.messages.toList())
        server.sendRaw("{\"x\":".toByteArray())
        Thread.sleep(100)
        assertEquals(4, rec.messages.size)
        server.sendRaw("1}\u0000".toByteArray())
        awaitTrue("split") { rec.messages.size == 5 }
        assertEquals("{\"x\":1}", rec.messages[4])
    }

    // 2
    fun testConnectsToServerThatListensLate() {
        val server = FakeSlangWcpServer.delayed(300).also { servers.add(it) }
        val rec = Rec()
        // connectTimeoutMillis 5000: an implementation that sleeps until the deadline between tries
        // would accept far later than the bound below.
        val s = session(server, rec, Timings(connectTimeoutMillis = 5_000, greetingTimeoutMillis = 2_000))
        val t0 = System.nanoTime()
        s.start()
        assertTrue("bind error: ${server.bindError()}", server.awaitAccepted(4_000))
        val acceptMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("accepted after $acceptMs ms", acceptMs < 1_500)
        server.sendFrame("hi")
        awaitTrue("message") { rec.messages == listOf("hi") }
        assertTrue(rec.closed.isEmpty())
    }

    // 3
    fun testConnectFailedNotBeforeTimeout() {
        val server = FakeSlangWcpServer.neverListening().also { servers.add(it) }
        val rec = Rec()
        val s = session(server, rec, Timings(connectTimeoutMillis = 400))
        val t0 = System.nanoTime()
        s.start()
        awaitTrue("closed") { rec.closed.isNotEmpty() }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(rec.closedAtNanos - t0)
        assertEquals(listOf(CloseReason.CONNECT_FAILED), rec.closed.toList())
        assertTrue("elapsed $elapsedMs", elapsedMs >= 390)
        assertTrue("elapsed $elapsedMs", elapsedMs < 3_000)
        assertTrue(rec.messages.isEmpty())
        rec.assertClosedLastOnce()
    }

    // 4
    fun testNoGreetingClosesConnection() {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec, Timings(greetingTimeoutMillis = 400))
        connected(server, s)
        awaitTrue("closed") { rec.closed.isNotEmpty() }
        assertEquals(listOf(CloseReason.NO_GREETING), rec.closed.toList())
        rec.assertClosedLastOnce()
        assertTrue(server.awaitPeerClosed(2_000))
    }

    // 5
    fun testPartialBytesDoNotExtendGreetingDeadline() {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec, Timings(greetingTimeoutMillis = 400))
        val t0 = System.nanoTime()
        connected(server, s)
        server.sendRaw("{\"a\"".toByteArray())
        val limit = t0 + TimeUnit.MILLISECONDS.toNanos(2_000)
        while (rec.closed.isEmpty() && System.nanoTime() < limit) {
            Thread.sleep(100)
            try {
                server.sendRaw("x".toByteArray())
            } catch (_: IOException) {
            }
        }
        assertEquals(listOf(CloseReason.NO_GREETING), rec.closed.toList())
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(rec.closedAtNanos - t0)
        assertTrue("elapsed $elapsedMs", elapsedMs in 350..1_200)
        assertTrue(rec.messages.isEmpty())
        rec.assertClosedLastOnce()
    }

    // 6
    fun testNoReadTimeoutAfterFirstMessage() {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec, Timings(greetingTimeoutMillis = 1_000))
        connected(server, s)
        server.sendFrame("hello")
        awaitTrue("greeting") { rec.messages.size == 1 }
        Thread.sleep(1_500)
        assertTrue(rec.closed.isEmpty())
        // The connection is still open, so the fake must not see a close.
        assertFalse(server.awaitPeerClosed(100))
        server.sendFrame("later")
        awaitTrue("later") { rec.messages.size == 2 }
        assertTrue(rec.closed.isEmpty())
    }

    // 7
    fun testPeerCloseReportsEofOnce() {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec)
        connected(server, s)
        server.sendFrame("hello")
        awaitTrue("greeting") { rec.messages.size == 1 }
        server.closeClient()
        awaitTrue("closed") { rec.closed.isNotEmpty() }
        // The fake closed its own side: that must not count as the peer closing.
        assertFalse(server.awaitPeerClosed(300))
        Thread.sleep(200)
        s.close()
        Thread.sleep(100)
        assertEquals(listOf(CloseReason.EOF), rec.closed.toList())
        rec.assertClosedLastOnce()
    }

    // 8
    fun testSendWritesFramesInOrderWithGapAfterEach() {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec, Timings(greetingTimeoutMillis = 5_000, writeGapMillis = 7))
        connected(server, s)
        s.send("one")
        s.send("two")
        s.send("three")
        assertTrue(server.awaitReceived(3, 3_000))
        awaitTrue("pauses") { pauses.size == 3 }
        assertEquals(listOf("one", "two", "three"), server.received())
        assertTrue("one\u0000two\u0000three\u0000".toByteArray().contentEquals(server.rawReceived()))
        assertEquals(listOf(7L, 7L, 7L), pauses.toList())
    }

    // 9
    fun testTcpNoDelayIsSet() {
        val server = listening()
        val s = session(server, Rec(), Timings(greetingTimeoutMillis = 5_000))
        assertFalse(s.tcpNoDelay)
        connected(server, s)
        awaitTrue("nodelay") { s.tcpNoDelay }
    }

    // 10
    fun testSendBeforeConnectIsDeliveredAfterConnect() {
        val server = FakeSlangWcpServer.delayed(300).also { servers.add(it) }
        val rec = Rec()
        val s = session(server, rec, Timings(connectTimeoutMillis = 2_000, greetingTimeoutMillis = 2_000))
        s.start()
        s.send("early1")
        s.send("early2")
        assertTrue(server.awaitReceived(2, 3_000))
        assertEquals(listOf("early1", "early2"), server.received())
    }

    // 11
    fun testWriteQueueLimitDropsAndKeepsOrder() {
        val server = listening()
        val rec = Rec()
        val gate = CountDownLatch(1)
        val s = session(
            server, rec, Timings(greetingTimeoutMillis = 5_000), maxWriteQueue = 3,
            pause = { gate.await(10, TimeUnit.SECONDS) },
        )
        connected(server, s)
        s.send("m0")
        assertTrue(server.awaitReceived(1, 3_000))
        // m0 is taken by the writer, which now waits in pause.
        for (i in 1..6) s.send("m$i")
        assertEquals(3, s.droppedCount)
        gate.countDown()
        assertTrue(server.awaitReceived(4, 3_000))
        Thread.sleep(150)
        assertEquals(listOf("m0", "m1", "m2", "m3"), server.received())
        assertEquals(3, s.droppedCount)
    }

    // 12
    fun testSendNeverThrows() {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec, Timings(greetingTimeoutMillis = 5_000))
        s.send("before-start")
        connected(server, s)
        server.sendFrame("hello")
        awaitTrue("greeting") { rec.messages.size == 1 }
        server.closeClient()
        awaitTrue("closed") { rec.closed.isNotEmpty() }
        for (i in 1..5) s.send("after-peer-close")
        s.close()
        for (i in 1..5) s.send("after-close")
        assertEquals(0, s.droppedCount)
        Thread.sleep(100)
        rec.assertClosedLastOnce()
        val fresh = session(listening(), Rec())
        fresh.send("never-started")
        fresh.close()
        fresh.send("closed-never-started")
    }

    // 13
    fun testOversizeFrameDeliversEarlierMessagesThenCloses() {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec, Timings(greetingTimeoutMillis = 5_000), maxMessageBytes = 16)
        connected(server, s)
        server.sendRaw("ok\u0000${"x".repeat(40)}".toByteArray())
        awaitTrue("closed") { rec.closed.isNotEmpty() }
        assertEquals(listOf(CloseReason.FRAME_TOO_LARGE), rec.closed.toList())
        assertEquals(listOf("ok"), rec.messages.toList())
        Thread.sleep(200)
        rec.assertClosedLastOnce()
        assertTrue(server.awaitPeerClosed(2_000))
    }

    // 14
    fun testCloseReportsClosedByOwnerOnceOnReaderThread() {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec, Timings(greetingTimeoutMillis = 5_000))
        connected(server, s)
        server.sendFrame("hello")
        awaitTrue("greeting") { rec.messages.size == 1 }
        s.close()
        awaitTrue("closed") { rec.closed.isNotEmpty() }
        s.close()
        Thread.sleep(150)
        assertEquals(listOf(CloseReason.CLOSED_BY_OWNER), rec.closed.toList())
        assertEquals(listOf("RTLume WCP reader"), rec.closedThreads.toList())
        assertEquals(false, rec.closedInterrupted)
        rec.assertClosedLastOnce()
        assertTrue(server.awaitPeerClosed(2_000))
    }

    // 15
    fun testCloseDuringConnectRetryIsFast() {
        val server = FakeSlangWcpServer.neverListening().also { servers.add(it) }
        val rec = Rec()
        val s = session(server, rec, Timings(connectRetryMillis = 5_000, connectTimeoutMillis = 10_000))
        s.start()
        Thread.sleep(150)
        val t0 = System.nanoTime()
        s.close()
        awaitTrue("closed", 2_000) { rec.closed.isNotEmpty() }
        val ms = TimeUnit.NANOSECONDS.toMillis(rec.closedAtNanos - t0)
        assertEquals(listOf(CloseReason.CLOSED_BY_OWNER), rec.closed.toList())
        assertTrue("took $ms", ms < 1_000)
        rec.assertClosedLastOnce()
    }

    // 16
    fun testCloseDuringPauseEndsWriter() {
        val server = listening()
        val rec = Rec()
        val gate = CountDownLatch(1)
        val s = session(
            server, rec, Timings(greetingTimeoutMillis = 5_000),
            pause = { gate.await(30, TimeUnit.SECONDS) },
        )
        connected(server, s)
        s.send("m0")
        assertTrue(server.awaitReceived(1, 3_000))
        awaitTrue("writer alive") { fakeThreads().any { it.name == "RTLume WCP writer" } }
        s.close()
        awaitTrue("writer gone") { fakeThreads().none { it.name == "RTLume WCP writer" } }
        assertEquals(1, gate.count)
        awaitTrue("closed") { rec.closed.isNotEmpty() }
        Thread.sleep(100)
        rec.assertClosedLastOnce()
    }

    // 17
    fun testOnMessageExceptionDoesNotStopReading() {
        val server = listening()
        val rec = Rec().also { it.failOn = "boom" }
        val s = session(server, rec)
        connected(server, s)
        server.sendFrame("boom")
        server.sendFrame("next")
        awaitTrue("next") { rec.messages.size == 2 }
        assertEquals(listOf("boom", "next"), rec.messages.toList())
        assertTrue(rec.closed.isEmpty())
    }

    // 18
    fun testStartAfterCloseDoesNothing() {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec)
        s.close()
        s.start()
        Thread.sleep(150)
        assertTrue(rec.closed.isEmpty())
        assertEquals(emptyList<String>(), fakeThreads().filter { it.name.startsWith("RTLume WCP ") }.map { it.name })
        assertFalse(server.awaitAccepted(100))
    }

    // 19
    fun testNonAsciiPayloadRoundTrips() {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec, Timings(greetingTimeoutMillis = 5_000))
        connected(server, s)
        val text = "{\"msg\":\"你好 世界\"}"
        server.sendFrame(text)
        awaitTrue("message") { rec.messages.size == 1 }
        assertEquals(text, rec.messages[0])
        s.send(text)
        assertTrue(server.awaitReceived(1, 3_000))
        assertTrue((text + "\u0000").toByteArray(Charsets.UTF_8).contentEquals(server.rawReceived()))
    }

    // 20 (F3)
    fun testGreetingTimeoutZeroClosesAtOnce() = noGreetingFast(0)

    // 21 (F3)
    fun testGreetingTimeoutOneClosesAtOnce() = noGreetingFast(1)

    private fun noGreetingFast(greetingMillis: Long) {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec, Timings(greetingTimeoutMillis = greetingMillis))
        connected(server, s)
        awaitTrue("closed", 2_000) { rec.closed.isNotEmpty() }
        assertEquals(listOf(CloseReason.NO_GREETING), rec.closed.toList())
        rec.assertClosedLastOnce()
    }

    // 22 (F8)
    fun testSendAfterCloseIsNotCountedAsDropped() {
        val server = listening()
        val rec = Rec()
        val gate = CountDownLatch(1)
        val s = session(
            server, rec, maxWriteQueue = 2,
            pause = { gate.await(10, TimeUnit.SECONDS) },
        )
        connected(server, s)
        s.send("m0")
        assertTrue(server.awaitReceived(1, 3_000))
        for (i in 1..5) s.send("m$i")
        assertEquals(3, s.droppedCount)
        s.close()
        for (i in 1..5) s.send("after-close$i")
        assertEquals(3, s.droppedCount)
        gate.countDown()
    }

    // 23 (F9)
    fun testStartTwiceConnectsOnce() {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec)
        s.start()
        s.start()
        assertTrue(server.awaitAccepted(3_000))
        Thread.sleep(300)
        assertEquals(1, fakeThreads().count { it.name == "RTLume WCP reader" })
        s.close()
        awaitTrue("closed") { rec.closed.isNotEmpty() }
        Thread.sleep(200)
        assertEquals(listOf(CloseReason.CLOSED_BY_OWNER), rec.closed.toList())
        rec.assertClosedLastOnce()
    }

    // 24 (F9)
    fun testSendBeforeStartIsDeliveredAfterConnect() {
        val server = listening()
        val s = session(server, Rec())
        s.send("pre1")
        s.send("pre2")
        connected(server, s)
        assertTrue(server.awaitReceived(2, 3_000))
        assertEquals(listOf("pre1", "pre2"), server.received())
    }

    // 25 (F9)
    fun testOnClosedThatThrowsStillEndsThreads() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        val uncaught = CopyOnWriteArrayList<String>()
        Thread.setDefaultUncaughtExceptionHandler { th, ex ->
            if (th.name.startsWith("RTLume WCP ")) uncaught.add("${th.name}: $ex")
        }
        try {
            onClosedThatThrows(uncaught)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(prev)
        }
    }

    private fun onClosedThatThrows(uncaught: List<String>) {
        val server = listening()
        val rec = Rec().also { it.failOnClosed = true }
        val s = session(server, rec)
        connected(server, s)
        server.sendFrame("hello")
        awaitTrue("greeting") { rec.messages.size == 1 }
        // The peer ends the session; close() is never called, so the writer ends only via the reader's cleanup.
        server.closeClient()
        awaitTrue("closed") { rec.closed.isNotEmpty() }
        awaitTrue("threads gone", 2_000) { fakeThreads().none { it.name.startsWith("RTLume WCP ") } }
        assertEquals(listOf(CloseReason.EOF), rec.closed.toList())
        rec.assertClosedLastOnce()
        assertTrue("uncaught exceptions: $uncaught", uncaught.isEmpty())
    }

    // 26 (F9): an RST makes read() throw SocketException on macOS and Linux alike, so IO_ERROR is asserted strictly.
    fun testResetFromPeerReportsIoError() {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec)
        connected(server, s)
        server.sendFrame("hello")
        awaitTrue("greeting") { rec.messages.size == 1 }
        server.resetClient()
        awaitTrue("closed") { rec.closed.isNotEmpty() }
        assertEquals("reason=${rec.closed} lastIoErrorClass=${s.lastIoErrorClass}", listOf(CloseReason.IO_ERROR), rec.closed.toList())
        assertEquals("reason=${rec.closed}", "java.net.SocketException", s.lastIoErrorClass)
        rec.assertClosedLastOnce()
        assertFalse(server.awaitPeerClosed(300))
    }

    // 27 (F9)
    fun testCloseWhileWriteIsBlockedEndsWriter() {
        val server = listening()
        val rec = Rec()
        val s = session(server, rec, maxWriteQueue = 4)
        // Before connecting, so the fake never issues a read and the received byte count stays 0.
        server.stopReading()
        connected(server, s)
        // In memory only: far more than loopback socket buffers hold, so write() blocks.
        val payloadBytes = 16 * 1024 * 1024
        s.send("x".repeat(payloadBytes))
        awaitTrue("writer alive") { fakeThreads().any { it.name == "RTLume WCP writer" } }
        // Prove the write is stuck inside write(), not finished and idle in queue.take().
        var topFrames = ""
        awaitTrue("writer blocked in write") {
            val st = Thread.getAllStackTraces().entries.firstOrNull { it.key.name == "RTLume WCP writer" }?.value
            topFrames = st?.take(4)?.joinToString { it.methodName } ?: "<no writer>"
            st != null && st.any { it.methodName.contains("write") }
        }
        val got0 = server.rawReceived().size
        Thread.sleep(300)
        val got = server.rawReceived().size
        assertEquals("fake still receiving: $got0 -> $got", got0, got)
        val stillIn = Thread.getAllStackTraces().entries.firstOrNull { it.key.name == "RTLume WCP writer" }?.value
        assertTrue("writer left write() (top frames: ${stillIn?.take(4)?.joinToString { it.methodName }})", stillIn != null && stillIn.any { it.methodName.contains("write") })
        assertTrue("fake received $got of $payloadBytes (writer top frames: $topFrames)", got < payloadBytes / 2)
        s.close()
        awaitTrue("writer gone", 5_000) { fakeThreads().none { it.name == "RTLume WCP writer" } }
        awaitTrue("closed", 5_000) { rec.closed.isNotEmpty() }
        Thread.sleep(100)
        assertEquals(listOf(CloseReason.CLOSED_BY_OWNER), rec.closed.toList())
        rec.assertClosedLastOnce()
    }

    // 28 (F9)
    fun testCloseRacingNoGreetingFiresOnce() {
        repeat(50) { i ->
            val server = listening()
            val rec = Rec()
            val s = session(server, rec, Timings(greetingTimeoutMillis = 1))
            connected(server, s)
            s.close()
            awaitTrue("closed #$i", 3_000) { rec.closed.isNotEmpty() }
            Thread.sleep(10)
            assertEquals("run $i events=${rec.events}", 1, rec.closed.size)
            assertTrue("run $i ${rec.closed}", rec.closed[0] == CloseReason.NO_GREETING || rec.closed[0] == CloseReason.CLOSED_BY_OWNER)
            rec.assertClosedLastOnce()
            server.close()
        }
    }
}
