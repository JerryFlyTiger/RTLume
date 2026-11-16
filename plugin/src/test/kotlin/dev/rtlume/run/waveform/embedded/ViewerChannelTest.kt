package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import dev.rtlume.run.waveform.embedded.ViewerChannel.PollResult

class ViewerChannelTest : TestCase() {

    private class Rec : ViewerChannel.Listener {
        val readies = AtomicInteger()
        val messages = CopyOnWriteArrayList<Pair<String, String>>()
        val logs = CopyOnWriteArrayList<Pair<String, String>>()
        @Volatile var onReadyHook: (() -> Unit)? = null
        override fun onReady(vt: String) {
            readies.incrementAndGet()
            onReadyHook?.invoke()
        }
        override fun onMessage(vt: String, json: String) { messages.add(vt to json) }
        override fun onLog(vt: String, text: String) { logs.add(vt to text) }
    }

    private companion object {
        const val LONG_POLL = 30_000L
    }

    private val threads = CopyOnWriteArrayList<Thread>()
    private val channels = CopyOnWriteArrayList<ViewerChannel>()

    override fun tearDown() {
        channels.forEach { it.close() }
        threads.forEach {
            it.join(5000)
            assertFalse("thread still alive: ${it.name}", it.isAlive)
        }
        super.tearDown()
    }

    private fun channel(rec: Rec, timeout: Long = 300, maxQueue: Int = 1024): ViewerChannel =
        ViewerChannel("v".repeat(32), rec, timeout, maxQueue).also { channels.add(it) }

    private class Async(val thread: Thread, val future: CompletableFuture<PollResult>) {
        fun get(): PollResult = future.get(2, TimeUnit.SECONDS)
    }

    private fun asyncPoll(ch: ViewerChannel, after: Long): Async {
        val f = CompletableFuture<PollResult>()
        val started = CountDownLatch(1)
        val t = Thread {
            started.countDown()
            try {
                f.complete(ch.poll(after))
            } catch (e: Throwable) {
                f.completeExceptionally(e)
            }
        }
        t.isDaemon = true
        t.name = "test-poll"
        threads.add(t)
        t.start()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        // Wait (bounded, 2 s) until the poller is parked or already finished; then return regardless.
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (t.isAlive && t.state != Thread.State.TIMED_WAITING && System.nanoTime() < limit) {
            Thread.sleep(10)
        }
        return Async(t, f)
    }

    private fun msgs(r: PollResult): ViewerChannel.PollResult.Messages {
        assertTrue("expected Messages, got $r", r is PollResult.Messages)
        return r as PollResult.Messages
    }

    fun testSendBeforeAcceptIsGated() {
        val ch = channel(Rec())
        ch.send("a")
        assertEquals(1L, ch.gatedCount)
        val r = msgs(ch.poll(0))
        assertEquals(emptyList<String>(), r.messages)
    }

    fun testThreeMessagesInOrder() {
        val ch = channel(Rec())
        ch.accept()
        ch.send("a"); ch.send("b"); ch.send("c")
        val r = msgs(ch.poll(0))
        assertEquals(listOf("a", "b", "c"), r.messages)
        assertEquals(3L, r.next)
    }

    fun testPollAcknowledgesEarlierMessages() {
        val ch = channel(Rec())
        ch.accept()
        ch.send("a"); ch.send("b"); ch.send("c")
        val r = msgs(ch.poll(0))
        ch.send("d")
        val r2 = msgs(ch.poll(r.next))
        assertEquals(listOf("d"), r2.messages)
        assertEquals(4L, r2.next)
        assertEquals(listOf("d"), msgs(ch.poll(0)).messages)
    }

    fun testUnconfirmedMessagesAreRedelivered() {
        val ch = channel(Rec())
        ch.accept()
        ch.send("a"); ch.send("b")
        assertEquals(listOf("a", "b"), msgs(ch.poll(0)).messages)
        assertEquals(listOf("a", "b"), msgs(ch.poll(0)).messages)
    }

    fun testSendWakesBlockedPoll() {
        val ch = channel(Rec(), timeout = LONG_POLL)
        ch.accept()
        val p = asyncPoll(ch, 0)
        ch.send("x")
        val r = msgs(p.get())
        assertEquals(listOf("x"), r.messages)
        assertEquals(1L, r.next)
    }

    fun testTimeoutReturnsEmptyAfterWaiting() {
        val ch = channel(Rec(), timeout = 300)
        val t0 = System.nanoTime()
        ch.accept()
        for (i in 1..7) ch.send("m$i")
        val r = msgs(ch.poll(7))
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertEquals(7L, r.next)
        assertEquals(emptyList<String>(), r.messages)
        assertTrue("waited only $ms ms", ms >= 250)
    }

    fun testSecondPollSupersedesFirst() {
        val ch = channel(Rec(), timeout = LONG_POLL)
        ch.accept()
        val p1 = asyncPoll(ch, 0)
        val p2 = asyncPoll(ch, 0)
        assertEquals(PollResult.Superseded, p1.get())
        ch.send("x")
        assertEquals(listOf("x"), msgs(p2.get()).messages)
    }

    fun testReadyResetsAndKeepsSeq() {
        val rec = Rec()
        val ch = channel(rec, timeout = LONG_POLL)
        ch.accept()
        ch.send("a"); ch.send("b")
        val p = asyncPoll(ch, 2)
        val base = ch.ready()
        assertEquals(3L, base)
        assertEquals(PollResult.Superseded, p.get())
        assertEquals(1, rec.readies.get())
        // gate closed again
        ch.send("gated")
        assertEquals(1L, ch.gatedCount)
        ch.accept()
        ch.send("c")
        val r = msgs(ch.poll(base))
        assertEquals(listOf("c"), r.messages)
        assertEquals(4L, r.next)
        // a poll from the stale page (after < base) no longer gets anything
        assertEquals(PollResult.Superseded, ch.poll(0))
    }

    fun testReadyListenerRunsWithoutLock() {
        val rec = Rec()
        val ch = channel(rec)
        val done = CompletableFuture<Unit>()
        rec.onReadyHook = {
            // Another thread must be able to take the channel lock while the listener runs.
            val t = Thread {
                ch.accept()
                ch.send("from-listener")
                done.complete(Unit)
            }
            t.isDaemon = true
            threads.add(t)
            t.start()
            done.get(5, TimeUnit.SECONDS)
        }
        val base = ch.ready()
        assertEquals(1L, base)
        assertEquals(listOf("from-listener"), msgs(ch.poll(base)).messages)
    }

    fun testQueueOverflowDropsNewest() {
        val ch = channel(Rec(), maxQueue = 3)
        ch.accept()
        for (i in 1..5) ch.send("m$i")
        assertEquals(2L, ch.droppedCount)
        assertEquals(listOf("m1", "m2", "m3"), msgs(ch.poll(0)).messages)
    }

    fun testBatchLimit() {
        val ch = channel(Rec(), maxQueue = 100)
        ch.accept()
        for (i in 1..70) ch.send("m$i")
        val r = msgs(ch.poll(0))
        assertEquals(64, r.messages.size)
        assertEquals(64L, r.next)
        val r2 = msgs(ch.poll(r.next))
        assertEquals(6, r2.messages.size)
        assertEquals("m65", r2.messages.first())
        assertEquals(70L, r2.next)
    }

    fun testClose() {
        val rec = Rec()
        val ch = channel(rec, timeout = LONG_POLL)
        ch.accept()
        val p = asyncPoll(ch, 0)
        ch.close()
        assertEquals(PollResult.Closed, p.get())
        assertTrue(ch.isClosed)
        assertEquals(PollResult.Closed, ch.poll(0))
        ch.send("a")
        ch.up("u")
        ch.log("l")
        ch.ready()
        ch.accept()
        ch.close()
        assertEquals(0, rec.readies.get())
        assertTrue(rec.messages.isEmpty())
        assertTrue(rec.logs.isEmpty())
        assertEquals(0L, ch.gatedCount)
        assertEquals(0L, ch.droppedCount)
    }

    fun testUpForwardsToListener() {
        val rec = Rec()
        val ch = channel(rec)
        ch.up("""{"a":1}""")
        assertEquals(listOf("v".repeat(32) to """{"a":1}"""), rec.messages.toList())
    }

    fun testLogSanitizesTruncatesAndLimits() {
        val rec = Rec()
        val ch = channel(rec)
        ch.log("a\nb\rc\u0000d")
        assertEquals("a b c d", rec.logs[0].second)
        ch.log("x".repeat(3000))
        assertEquals(2000, rec.logs[1].second.length)
        for (i in 3..25) ch.log("n$i")
        assertEquals(20, rec.logs.size)
    }

    fun testNegativeAfterRejected() {
        val ch = channel(Rec())
        try {
            ch.poll(-1)
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
        }
    }

    fun testInterruptedPollThenNewPollWorks() {
        val ch = channel(Rec(), timeout = LONG_POLL)
        ch.accept()
        val p = asyncPoll(ch, 0)
        p.thread.interrupt()
        try {
            p.future.get(2, TimeUnit.SECONDS)
            fail("expected InterruptedException")
        } catch (e: java.util.concurrent.ExecutionException) {
            assertTrue(e.cause.toString(), e.cause is InterruptedException)
        }
        val p2 = asyncPoll(ch, 0)
        ch.send("x")
        assertEquals(listOf("x"), msgs(p2.get()).messages)
    }

    fun testReadyClearsQueuedMessages() {
        // Full queue (maxQueue 2) before ready: without queue.clear() the later sends would be dropped.
        val ch = channel(Rec(), maxQueue = 2)
        ch.accept()
        ch.send("a"); ch.send("b")
        val base = ch.ready()
        ch.accept()
        ch.send("c"); ch.send("d")
        assertEquals(0L, ch.droppedCount)
        assertEquals(listOf("c", "d"), msgs(ch.poll(base)).messages)
    }

    fun testStalePollIsSupersededWithoutDisturbingNewPoll() {
        val ch = channel(Rec(), timeout = LONG_POLL)
        ch.accept()
        ch.send("a"); ch.send("b")
        val base = ch.ready()
        assertEquals(3L, base)
        ch.accept()
        val fresh = asyncPoll(ch, base)
        assertEquals(PollResult.Superseded, asyncPoll(ch, 1).get())
        assertEquals(PollResult.Superseded, asyncPoll(ch, 0).get())
        ch.send("x")
        val r = msgs(fresh.get())
        assertEquals(listOf("x"), r.messages)
        assertEquals(4L, r.next)
    }

    fun testStalePollAtOldLastSeqIsSuperseded() {
        val ch = channel(Rec(), timeout = LONG_POLL)
        ch.accept()
        ch.send("a"); ch.send("b")
        val oldLastSeq = 2L
        val base = ch.ready()
        assertEquals(oldLastSeq + 1, base)
        ch.accept()
        val fresh = asyncPoll(ch, base)
        assertEquals(PollResult.Superseded, asyncPoll(ch, oldLastSeq).get())
        ch.send("x")
        assertEquals(listOf("x"), msgs(fresh.get()).messages)
    }

    fun testAfterBeyondLastSeqIsClamped() {
        val ch = channel(Rec(), timeout = 300)
        ch.accept()
        ch.send("a"); ch.send("b")
        val r = msgs(ch.poll(1000))
        assertEquals(2L, r.next)
        assertEquals(emptyList<String>(), r.messages)
        val longCh = channel(Rec(), timeout = LONG_POLL)
        longCh.accept()
        longCh.send("a"); longCh.send("b")
        val p = asyncPoll(longCh, 1000)
        longCh.send("c")
        val r2 = msgs(p.get())
        assertEquals(listOf("c"), r2.messages)
        assertEquals(3L, r2.next)
    }

    fun testSendOnClosedChannelIsNotGated() {
        val ch = channel(Rec())
        ch.close()
        ch.send("a")
        assertEquals(0L, ch.gatedCount)
    }

    fun testReadyOnClosedChannelReturnsLastSeqWithoutListener() {
        val rec = Rec()
        val ch = channel(rec)
        ch.accept()
        ch.send("a"); ch.send("b")
        assertEquals(3L, ch.ready())
        assertEquals(1, rec.readies.get())
        // Move the last seq past the ready base so the two cannot be confused below.
        ch.accept()
        ch.send("c")
        ch.close()
        assertEquals(PollResult.Closed, ch.poll(0))
        assertEquals(4L, ch.ready())
        assertEquals(1, rec.readies.get())
    }

    fun testListenerExceptionPropagatesAfterStateChange() {
        val rec = Rec()
        rec.onReadyHook = { throw IllegalStateException("boom") }
        val ch = channel(rec)
        ch.accept()
        try {
            ch.ready()
            fail("expected IllegalStateException")
        } catch (expected: IllegalStateException) {
        }
        ch.send("a")
        assertEquals(1L, ch.gatedCount)
    }

    fun testInterruptedThreadPollThrowsEvenWithQueuedMessages() {
        val ch = channel(Rec())
        ch.accept()
        ch.send("a")
        val f = CompletableFuture<PollResult>()
        val t = Thread {
            Thread.currentThread().interrupt()
            try {
                f.complete(ch.poll(0))
            } catch (e: Throwable) {
                f.completeExceptionally(e)
            }
        }
        t.isDaemon = true
        threads.add(t)
        t.start()
        try {
            f.get(2, TimeUnit.SECONDS)
            fail("expected InterruptedException")
        } catch (e: java.util.concurrent.ExecutionException) {
            assertTrue(e.cause.toString(), e.cause is InterruptedException)
        }
    }
}
