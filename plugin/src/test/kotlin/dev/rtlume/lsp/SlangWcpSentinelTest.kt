package dev.rtlume.lsp

import dev.rtlume.lsp.SlangWcpSentinel.State
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SlangWcpSentinelTest {
    private fun linked() = SlangWcpSentinel().apply {
        markSent()
        feed("WCP connection established\n")
    }

    @Test
    fun lineSplitAcrossChunks() {
        val s = SlangWcpSentinel().apply { markSent() }
        s.feed("WCP connection est")
        assertEquals(State.AWAITING, s.state)
        s.feed("ablished\n")
        assertEquals(State.LINKED, s.state)
    }

    @Test
    fun unterminatedLineIsNotClassified() {
        val s = linked()
        s.feed("WCP server disconnected")
        assertEquals(State.LINKED, s.state)
        s.feed("\n")
        assertEquals(State.DEAD, s.state)
    }

    @Test
    fun multipleLinesInOneChunk() {
        val s = SlangWcpSentinel().apply { markSent() }
        s.feed("WCP connection established\nWCP S2C MESSAGE: x\nWCP server disconnected\n")
        assertEquals(State.DEAD, s.state)
    }

    @Test
    fun crlf() {
        val s = SlangWcpSentinel().apply { markSent() }
        s.feed("WCP connection established\r\n")
        assertEquals(State.LINKED, s.state)
        s.feed("WCP server disconnected\r\n")
        assertEquals(State.DEAD, s.state)
    }

    @Test
    fun everyStopLineIsDead() {
        val lines = listOf(
            "WCP server disconnected",
            "WCP timed out waiting for server greeting",
            "WCP greeting was not a greeting type",
            "WCP greeting was not version 0",
            "WCP greeting did not contain load command",
            "Problem decoding WCP greeting",
            "WCP recv() failure: Bad file descriptor",
            "WCP select() failure: Interrupted system call",
            "Problem creating WCP socket: x",
            "Problem binding to WCP port: x",
            "Problem discovering WCP port number: x",
            "Problem listening to WCP port: x",
            "Problem accepting WCP connection: x",
        )
        for (line in lines) {
            val s = linked()
            s.feed("$line\n")
            assertEquals(line, State.DEAD, s.state)
            assertFalse(line, s.canSend())
        }
    }

    @Test
    fun unknownWcpLineIsDead() {
        for (line in listOf("WCP xxx", "WCP send failed")) {
            val s = linked()
            s.feed("$line\n")
            assertEquals(line, State.DEAD, s.state)
        }
    }

    @Test
    fun harmlessPrefixesDoNotChangeState() {
        val harmless = listOf("WCP S2C MESSAGE: {}", "WCP S2C decode error", "WCP S2C event decode error", "WCP S2C Error: e x")
        for (line in harmless) {
            for (start in listOf(State.FRESH, State.AWAITING, State.LINKED)) {
                val s = SlangWcpSentinel()
                if (start != State.FRESH) s.markSent()
                if (start == State.LINKED) s.feed("WCP connection established\n")
                s.feed("$line\n")
                assertEquals("$line from $start", start, s.state)
            }
        }
    }

    @Test
    fun nonPrefixNonStopLinesIgnored() {
        val s = linked()
        s.feed(" <---slang.openWaveform\n")
        assertEquals(State.LINKED, s.state)
        // not trimmed: leading spaces mean not a WCP line (checked on FRESH, where "established" would move it)
        val fresh = SlangWcpSentinel()
        fresh.feed("  WCP connection established\n")
        assertEquals(State.FRESH, fresh.state)
    }

    @Test
    fun leadingSpaceStopLineIsDead() {
        val s = linked()
        s.feed("  WCP server disconnected\n")
        assertEquals(State.DEAD, s.state)
    }

    @Test
    fun lifecycle() {
        val s = SlangWcpSentinel()
        assertEquals(State.FRESH, s.state)
        assertTrue(s.canSend())
        s.markSent()
        assertEquals(State.AWAITING, s.state)
        assertFalse(s.canSend())
        s.markSent()
        assertEquals(State.AWAITING, s.state)
        s.feed("WCP connection established\n")
        assertEquals(State.LINKED, s.state)
        assertTrue(s.canSend())
        s.markSent()
        assertEquals(State.LINKED, s.state)
    }

    @Test
    fun establishedFromFreshLinks() {
        val s = SlangWcpSentinel()
        s.feed("WCP connection established\n")
        assertEquals(State.LINKED, s.state)
    }

    @Test
    fun deadIsPermanent() {
        val s = linked()
        s.feed("WCP server disconnected\n")
        assertEquals(State.DEAD, s.state)
        s.feed("WCP connection established\n")
        assertEquals(State.DEAD, s.state)
        s.markSent()
        assertEquals(State.DEAD, s.state)
        assertFalse(s.canSend())
    }

    @Test
    fun overlongDeadLineStillDead() {
        val s = linked()
        s.feed("WCP server disconnected" + "x".repeat(10_000))
        s.feed("y".repeat(5_000) + "\n")
        assertEquals(State.DEAD, s.state)
    }

    @Test
    fun overlongHarmlessLineStaysHarmless() {
        val s = linked()
        s.feed("WCP S2C MESSAGE: " + "x".repeat(10_000))
        s.feed("z".repeat(5_000) + "\n")
        assertEquals(State.LINKED, s.state)
        // and the next line is not polluted by the dropped tail
        s.feed("Info something\n")
        assertEquals(State.LINKED, s.state)
    }

    @Test
    fun concurrentFeedAndCanSend() {
        val s = SlangWcpSentinel()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val done = CountDownLatch(4)
            val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
            repeat(2) {
                pool.execute {
                    try {
                        repeat(2000) { s.feed("WCP S2C MESSAGE: a\nWCP connection established\n") }
                    } catch (t: Throwable) { errors.add(t) } finally { done.countDown() }
                }
            }
            repeat(2) {
                pool.execute {
                    try {
                        repeat(20000) { s.canSend(); s.markSent(); s.state }
                    } catch (t: Throwable) { errors.add(t) } finally { done.countDown() }
                }
            }
            assertTrue("workers finished", done.await(20, TimeUnit.SECONDS))
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(State.LINKED, s.state)
            s.feed("WCP server disconnected\n")
            assertEquals(State.DEAD, s.state)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun stopPhraseGluedBehindForeignHalfLineIsDead() {
        val s = linked()
        s.feed(" <---slang.x(1)WCP server disconnected\n")
        assertEquals(State.DEAD, s.state)
    }

    @Test
    fun everyStopPhraseIsDeadWhenGlued() {
        for (p in listOf(
            "WCP server disconnected", "WCP recv() failure: x", "WCP select() failure: x",
            "WCP timed out waiting for server greeting", "WCP greeting was not a greeting type",
            "WCP greeting did not contain a command", "Problem decoding WCP greeting",
        )) {
            val s = linked()
            s.feed("--->foo$p\n")
            assertEquals(p, State.DEAD, s.state)
        }
    }

    @Test
    fun infoNotifCreatingWcpStillIgnored() {
        val s = linked()
        s.feed("Info Notif: Opening waveform from /x.vcd (creating WCP)\n")
        assertEquals(State.LINKED, s.state)
    }

    @Test
    fun tryMarkSentFromEachState() {
        val fresh = SlangWcpSentinel()
        assertTrue(fresh.tryMarkSent())
        assertEquals(State.AWAITING, fresh.state)
        assertFalse(fresh.tryMarkSent())
        assertEquals(State.AWAITING, fresh.state)

        val linked = linked()
        assertTrue(linked.tryMarkSent())
        assertEquals(State.LINKED, linked.state)

        val dead = SlangWcpSentinel().apply { feed("WCP server disconnected\n") }
        assertFalse(dead.tryMarkSent())
        assertEquals(State.DEAD, dead.state)
    }

    @Test
    fun gluedHarmlessEchoWithoutStopPhraseStaysLinked() {
        val s = linked()
        s.feed(" <---slang.x(1)WCP S2C MESSAGE: {}\n")
        assertEquals(State.LINKED, s.state)
    }

    @Test
    fun harmlessEchoCarryingStopPhraseStaysLinked() {
        val s = linked()
        s.feed("WCP S2C MESSAGE: ...WCP server disconnected...\n")
        assertEquals(State.LINKED, s.state)
    }

    @Test
    fun infoNotifReusingWcpStaysLinked() {
        val s = linked()
        s.feed("Info Notif: Opening waveform from /x.vcd (reusing WCP)\n")
        assertEquals(State.LINKED, s.state)
    }

    @Test
    fun tryMarkSentOnFreshHasExactlyOneWinner() {
        // Both threads are forced to read FRESH before either one writes. A read-then-set implementation (reading via the hooked read)
        // lets both return true; the CAS loop lets exactly one win. The barrier covers only the first two
        // state reads (one per thread), so the CAS loser's re-read does not block. Replaces the former
        // 1000-round latch race, which could not hit the microsecond-wide window reliably.
        // Only valid for a lock-free CAS implementation: a `@Synchronized` tryMarkSent would hang here until the
        // 10 s barrier timeout (that is not a product bug). A first round that reads the state twice per thread
        // does not hang; it fails the `reads == 3` assertion below.
        val reads = AtomicInteger()
        val barrier = CyclicBarrier(2)
        val s = SlangWcpSentinel { if (reads.incrementAndGet() <= 2) barrier.await(10, TimeUnit.SECONDS) }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = (1..2).map { pool.submit<Boolean> { s.tryMarkSent() } }
            val wins = futures.count { it.get(20, TimeUnit.SECONDS) }
            assertEquals(1, wins)
            // Two starting reads plus the CAS loser's re-read; proves the hook (and so readState) is really on the path.
            assertEquals(3, reads.get())
            assertEquals(State.AWAITING, s.state)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test(timeout = 10_000) // a retry loop that never converges must fail, not hang the suite
    fun tryMarkSentRetriesWhenStderrLinksBetweenReadAndCas() {
        var fired = false
        lateinit var s: SlangWcpSentinel
        s = SlangWcpSentinel {
            if (!fired) {
                fired = true
                s.feed("WCP connection established\n")
            }
        }
        assertTrue(s.tryMarkSent())
        assertEquals(State.LINKED, s.state)
    }

    @Test(timeout = 10_000) // a retry loop that never converges must fail, not hang the suite
    fun tryMarkSentRetriesWhenStderrKillsBetweenReadAndCas() {
        var fired = false
        lateinit var s: SlangWcpSentinel
        s = SlangWcpSentinel {
            if (!fired) {
                fired = true
                s.feed("WCP server disconnected\n")
            }
        }
        assertFalse(s.tryMarkSent())
        assertEquals(State.DEAD, s.state)
    }

    private val started1 = "INFO: Server started with pid: 1\n"
    private val started2 = "INFO: Server started with pid: 2\n"

    @Test
    fun r1StartedLineDoesNotTouchAwaitingFirstLineArrivingLate() {
        val s = SlangWcpSentinel()
        // The first STARTED line can reach the plugin after the first open (stdout/stderr are separate pipes).
        assertTrue(s.tryMarkSent())
        s.feed(started1)
        assertEquals(State.AWAITING, s.state)
    }

    /** R11: a first STARTED line eaten by a glued half line must not make the next slang's line count as "first". */
    @Test
    fun r11GluedFirstStartedLineStillLetsNextStartedReset() {
        val s = SlangWcpSentinel()
        s.feed("xx INFO: Server started with pid: 1\n")
        s.feed("WCP connection established\n")
        s.feed("WCP server disconnected\n")
        assertEquals(State.DEAD, s.state)
        s.feed(started2)
        assertEquals(State.FRESH, s.state)
    }

    @Test
    fun r2SecondStartedLineResetsDead() {
        val s = SlangWcpSentinel()
        s.feed(started1)
        s.feed("WCP connection established\n")
        s.feed("WCP server disconnected\n")
        assertEquals(State.DEAD, s.state)
        s.feed(started2)
        assertEquals(State.FRESH, s.state)
        assertTrue(s.canSend())
    }

    @Test
    fun r3SecondStartedLineKeepsAwaiting() {
        val s = SlangWcpSentinel()
        s.feed(started1)
        assertTrue(s.tryMarkSent())
        assertEquals(State.AWAITING, s.state)
        s.feed(started2)
        assertEquals(State.AWAITING, s.state)
        assertFalse(s.canSend())
    }

    @Test
    fun r3bAwaitingThenSecondStartedThenEstablishedIsLinked() {
        val s = SlangWcpSentinel()
        s.feed(started1)
        assertTrue(s.tryMarkSent())
        s.feed(started2)
        s.feed("WCP connection established\n")
        assertEquals(State.LINKED, s.state)
    }

    @Test
    fun r4SecondStartedLineResetsLinked() {
        val s = SlangWcpSentinel()
        s.feed(started1)
        s.feed("WCP connection established\n")
        assertEquals(State.LINKED, s.state)
        s.feed(started2)
        assertEquals(State.FRESH, s.state)
    }

    @Test
    fun r5NewSlangWorksNormallyAfterReset() {
        val s = SlangWcpSentinel()
        s.feed(started1)
        s.feed("WCP connection established\n")
        s.feed("WCP server disconnected\n")
        s.feed(started2)
        assertTrue(s.tryMarkSent())
        assertEquals(State.AWAITING, s.state)
        s.feed("WCP connection established\n")
        assertEquals(State.LINKED, s.state)
        s.feed("WCP server disconnected\n")
        assertEquals(State.DEAD, s.state)
        s.feed("INFO: Server started with pid: 3\n")
        assertEquals(State.FRESH, s.state)
    }

    @Test
    fun r6StartedNotAtLineStartIsIgnored() {
        val s = SlangWcpSentinel()
        s.feed(started1)
        s.feed("WCP server disconnected\n")
        assertEquals(State.DEAD, s.state)
        s.feed(" INFO: Server started with pid: 2\n")
        assertEquals(State.DEAD, s.state)
        s.feed("xx INFO: Server started with pid: 2\n")
        assertEquals(State.DEAD, s.state)
    }

    @Test
    fun r7StartedLineSplitAcrossChunks() {
        val s = SlangWcpSentinel()
        s.feed(started1)
        s.feed("WCP server disconnected\n")
        assertEquals(State.DEAD, s.state)
        s.feed("INFO: Server sta")
        assertEquals(State.DEAD, s.state)
        s.feed("rted with pid: 2\n")
        assertEquals(State.FRESH, s.state)
    }

    @Test
    fun r8SingleStartedLineDoesNotDisableTheSentinel() {
        val s = SlangWcpSentinel()
        s.feed(started1)
        s.feed("WCP connection established\n")
        assertEquals(State.LINKED, s.state)
        s.feed("WCP server disconnected\n")
        assertEquals(State.DEAD, s.state)
    }

    @Test
    fun r9OtherInfoLinesDoNotResetDeadOrLinked() {
        val others = listOf(
            "INFO: Server initialized at /tmp/ws\n",
            "INFO: Using workspace folder: /tmp/ws\n",
            "INFO: Server shutting down\n",
        )
        for (start in listOf(State.DEAD, State.LINKED)) {
            val s = SlangWcpSentinel()
            s.feed(started1)
            s.feed("WCP connection established\n")
            if (start == State.DEAD) s.feed("WCP server disconnected\n")
            assertEquals(start, s.state)
            for (l in others) {
                s.feed(l)
                assertEquals("after $l", start, s.state)
            }
        }
    }

    /** R10: a half stop line glued in front of the STARTED line makes it a stop line; over-blocking is the accepted safe direction. */
    @Test
    fun r10GluedStartedBehindHalfStopLineStaysDeadAcceptedSafeDirection() {
        val s = SlangWcpSentinel()
        s.feed(started1)
        s.feed("WCP connection established\n")
        assertEquals(State.LINKED, s.state)
        s.feed("WCP server disc")
        s.feed(started2)
        assertEquals(State.DEAD, s.state)
    }
}
