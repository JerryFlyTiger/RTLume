package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class StallWatchdogTest : TestCase() {

    private companion object {
        const val STALL_MS = 1000L
        const val STALL_NS = 1_000_000_000L
        val EXIT: () -> Unit = {}
        val POISON: () -> Unit = {}
    }

    private val clock = AtomicLong(0)
    private val workers = CopyOnWriteArrayList<Worker>()
    private val watchdogs = CopyOnWriteArrayList<StallWatchdog>()

    override fun tearDown() {
        // Each resource is released on its own; the first failure is rethrown once all are done.
        var first: Throwable? = null
        fun guarded(f: () -> Unit) {
            try {
                f()
            } catch (t: Throwable) {
                if (first == null) first = t
            }
        }
        watchdogs.forEach { guarded { it.stopTimer() } }
        workers.forEach { guarded { it.shutdown() } }
        guarded { super.tearDown() }
        first?.let { throw it }
    }

    private fun wd(startNanos: Long = 0, stallMs: Long = STALL_MS, fake: Boolean = true): StallWatchdog {
        clock.set(startNanos)
        val w = if (fake) StallWatchdog(stallMs, clock::get) else StallWatchdog(stallMs)
        watchdogs.add(w)
        return w
    }

    private val defaultOnInterrupt: () -> String = {
        // Like a real blocked I/O call: report the interrupt to whoever is above us by restoring the flag.
        Thread.currentThread().interrupt()
        "interrupted"
    }

    /** A daemon thread that executes commands, so a test can drive open/io/progress/close on it. */
    private inner class Worker(val wd: StallWatchdog, name: String = "StallWatchdogTest worker") {
        private val outer = LinkedBlockingQueue<() -> Unit>()
        private val inner = LinkedBlockingQueue<() -> Unit>()
        @Volatile var ioDone = CompletableFuture<Result<String>>()
        @Volatile var flagAfterIo = false
        val thread = Thread {
            try {
                while (true) {
                    val c = outer.poll(10, TimeUnit.SECONDS) ?: break
                    if (c === POISON) break
                    c()
                }
            } catch (_: InterruptedException) {
            }
        }.also { it.name = name; it.isDaemon = true; it.start() }

        init {
            workers.add(this)
        }

        fun <T> onThread(f: () -> T): T {
            val fut = CompletableFuture<T>()
            outer.put { try { fut.complete(f()) } catch (t: Throwable) { fut.completeExceptionally(t) } }
            return fut.get(5, TimeUnit.SECONDS)
        }

        fun open(label: String = "test") = onThread { wd.open(label) }

        /** Enters an io section; returns once the section is entered. Result lands in [ioDone]. */
        fun startIo(onInterrupt: () -> String = defaultOnInterrupt) {
            val done = CompletableFuture<Result<String>>()
            ioDone = done
            val entered = CountDownLatch(1)
            outer.put {
                val r = runCatching {
                    wd.io {
                        entered.countDown()
                        innerLoop(onInterrupt)
                    }
                }
                flagAfterIo = Thread.currentThread().isInterrupted
                Thread.interrupted()
                done.complete(r)
            }
            assertTrue("worker did not enter io", entered.await(5, TimeUnit.SECONDS))
        }

        private fun innerLoop(onInterrupt: () -> String): String {
            while (true) {
                val c = try {
                    inner.poll(10, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    return onInterrupt()
                } ?: return "timeout"
                if (c === EXIT) return "exit"
                c()
            }
        }

        /** Runs [f] on the worker thread while it sits inside its io section. */
        fun <T> inIo(f: () -> T): T {
            val fut = CompletableFuture<T>()
            inner.put { try { fut.complete(f()) } catch (t: Throwable) { fut.completeExceptionally(t) } }
            return fut.get(5, TimeUnit.SECONDS)
        }

        fun endIo(): Result<String> {
            inner.put(EXIT)
            return awaitIo()
        }

        fun awaitIo(): Result<String> = ioDone.get(5, TimeUnit.SECONDS)

        fun shutdown() {
            inner.offer(EXIT)
            outer.offer(POISON)
            thread.join(5000)
            assertFalse("worker still alive: ${thread.name}", thread.isAlive)
        }
    }

    private fun worker(wd: StallWatchdog, name: String = "StallWatchdogTest worker") = Worker(wd, name)

    private fun assertStalled(r: Result<String>) {
        val e = r.exceptionOrNull()
        assertTrue("expected StalledException, got $r", e is StallWatchdog.StalledException)
    }

    // U1
    fun testNotInIoIsNeverInterrupted() {
        val wd = wd()
        val w = worker(wd)
        w.open()
        clock.set(100 * STALL_NS)
        wd.scan()
        assertEquals(0, wd.interrupts.get())
    }

    // U2
    fun testExpiryBoundaryFiresExactlyOnce() {
        val wd = wd()
        val w = worker(wd)
        val hold = CountDownLatch(1)
        w.open()
        w.startIo {
            // Stay inside the section after the interrupt so a second scan() could (wrongly) fire again.
            hold.await(10, TimeUnit.SECONDS)
            "held"
        }
        clock.set(STALL_NS - 1)
        wd.scan()
        assertEquals(0, wd.interrupts.get())
        clock.set(STALL_NS)
        wd.scan()
        assertEquals(1, wd.interrupts.get())
        wd.scan()
        wd.scan()
        assertEquals(1, wd.interrupts.get())
        hold.countDown()
        assertStalled(w.awaitIo())
    }

    // U3
    fun testProgressRestartsTheClock() {
        val wd = wd()
        val w = worker(wd)
        w.open()
        w.startIo()
        clock.set(900_000_000L)
        w.inIo { wd.progress() }
        clock.set(STALL_NS)
        wd.scan()
        assertEquals("old deadline must not fire after progress", 0, wd.interrupts.get())
        clock.set(900_000_000L + STALL_NS - 1)
        wd.scan()
        assertEquals(0, wd.interrupts.get())
        clock.set(900_000_000L + STALL_NS)
        wd.scan()
        assertEquals(1, wd.interrupts.get())
        assertStalled(w.awaitIo())
    }

    // U4
    fun testFiredAndNormalReturnThrowsStalledAndClearsFlag() {
        val wd = wd()
        val w = worker(wd)
        w.open()
        w.startIo()
        clock.set(STALL_NS)
        wd.scan()
        assertStalled(w.awaitIo())
        assertFalse("interrupt flag must be cleared", w.flagAfterIo)
    }

    // U5
    fun testFiredAndBlockThrowsKeepsOriginalExceptionAndClearsFlag() {
        val wd = wd()
        val w = worker(wd)
        val original = IOException("x")
        w.open()
        w.startIo {
            Thread.currentThread().interrupt()
            throw original
        }
        clock.set(STALL_NS)
        wd.scan()
        val e = w.awaitIo().exceptionOrNull()
        assertSame(original, e)
        assertEquals("no suppressed exceptions expected", 0, original.suppressed.size)
        assertFalse("interrupt flag must be cleared", w.flagAfterIo)
    }

    // U6
    fun testForeignInterruptIsNotClearedNorConverted() {
        val wd = wd()
        val w = worker(wd)
        w.open()
        w.startIo()
        w.thread.interrupt()
        val r = w.awaitIo()
        assertEquals("interrupted", r.getOrNull())
        assertTrue("foreign interrupt flag must stay set", w.flagAfterIo)
        assertEquals(0, wd.interrupts.get())
    }

    // U7
    fun testRearmedForNextSection() {
        val wd = wd()
        val w = worker(wd)
        w.open()
        w.startIo()
        clock.set(STALL_NS)
        wd.scan()
        assertStalled(w.awaitIo())
        assertEquals(1, wd.interrupts.get())

        w.startIo()
        wd.scan()
        assertEquals("second section must restart its clock", 1, wd.interrupts.get())
        clock.set(2 * STALL_NS - 1)
        wd.scan()
        assertEquals(1, wd.interrupts.get())
        clock.set(2 * STALL_NS)
        wd.scan()
        assertEquals(2, wd.interrupts.get())
        assertStalled(w.awaitIo())
    }

    // U8
    fun testCloseUnregisters() {
        val wd = wd()
        val w = worker(wd)
        w.open()
        assertEquals(1, wd.activeCount())
        w.startIo()
        w.inIo { wd.close() }
        assertEquals(0, wd.activeCount())
        clock.set(100 * STALL_NS)
        wd.scan()
        assertEquals(0, wd.interrupts.get())
        assertEquals("exit", w.endIo().getOrNull())
        w.open()
        assertEquals(1, wd.activeCount())
        w.onThread { wd.close() }
        assertEquals(0, wd.activeCount())
    }

    // U9
    fun testNestedIoAndDoubleOpenAreRejected() {
        val wd = wd()
        val w = worker(wd)
        w.open()
        val dup = w.onThread { runCatching { wd.open("again") }.exceptionOrNull() }
        assertTrue("double open: $dup", dup is IllegalStateException)
        w.startIo()
        val nested = w.inIo { runCatching { wd.io { 1 } }.exceptionOrNull() }
        assertTrue("nested io: $nested", nested is IllegalStateException)
        assertEquals("exit", w.endIo().getOrNull())
    }

    // U10
    fun testUnregisteredThreadRunsUnwatched() {
        val wd = wd()
        assertEquals(42, wd.io { 42 })
        wd.progress()
        wd.close()
        assertEquals(0, wd.activeCount())
    }

    // U11
    fun testOnlyTheExpiredThreadIsInterrupted() {
        val wd = wd()
        val a = worker(wd, "StallWatchdogTest worker A")
        val b = worker(wd, "StallWatchdogTest worker B")
        a.open("a")
        b.open("b")
        a.startIo()
        clock.set(STALL_NS / 2)
        b.startIo()
        clock.set(STALL_NS)
        wd.scan()
        assertEquals(1, wd.interrupts.get())
        assertStalled(a.awaitIo())
        assertFalse("b must not be interrupted", b.ioDone.isDone)
        assertEquals("exit", b.endIo().getOrNull())
        assertFalse(b.flagAfterIo)
    }

    // U12
    fun testNanoTimeOverflowIsHandled() {
        val wd = wd(startNanos = Long.MAX_VALUE - 5)
        val w = worker(wd)
        w.open()
        w.startIo()
        // Right after entering, no time has passed: a wrapped `now >= since + stall` comparison would fire here.
        wd.scan()
        assertEquals(0, wd.interrupts.get())
        clock.set(clock.get() + (STALL_NS - 1))
        assertTrue("clock must have wrapped", clock.get() < 0)
        wd.scan()
        assertEquals(0, wd.interrupts.get())
        clock.set(clock.get() + 1)
        wd.scan()
        assertEquals(1, wd.interrupts.get())
        assertStalled(w.awaitIo())
    }

    private fun threadsNamed(name: String): List<Thread> =
        Thread.getAllStackTraces().keys.filter { it.name == name && it.isAlive }

    private fun waitUntil(what: String, timeoutMs: Long, cond: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!cond()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for: $what")
            Thread.sleep(20)
        }
    }

    // U13
    fun testTimerScansOnItsOwnAndStops() {
        val timerName = "StallWatchdogTest timer U13"
        val wd = wd(stallMs = 100, fake = false)
        val w = worker(wd)
        w.open()
        wd.startTimer(timerName)
        wd.startTimer(timerName)
        assertEquals("startTimer twice must not add a thread", 1, threadsNamed(timerName).size)
        assertTrue(threadsNamed(timerName).single().isDaemon)
        w.startIo()
        val r = w.ioDone.get(5, TimeUnit.SECONDS)
        assertStalled(r)
        assertEquals(1, wd.interrupts.get())
        wd.stopTimer()
        waitUntil("timer thread gone", 5000) { threadsNamed(timerName).isEmpty() }
        wd.stopTimer()
    }

    // U14
    fun testNonPositiveTimeoutIsRejected() {
        for (bad in longArrayOf(0L, -1L)) {
            try {
                StallWatchdog(bad)
                fail("expected IllegalArgumentException for $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    private fun expectIse(what: String, f: () -> Unit) {
        try {
            f()
            fail("$what: expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals(what, "nested io section", e.message)
        }
    }

    // U15
    fun testEnterLeaveReportsAndClearsTheInterrupt() {
        val wd = wd()
        val w = worker(wd)
        w.open()
        // scan() runs on the worker itself so the interrupt cannot kill the idle command loop.
        val (fired1, flag1) = w.onThread {
            wd.enter()
            clock.addAndGet(STALL_NS)
            wd.scan()
            val r = wd.leave()
            val fl = Thread.currentThread().isInterrupted
            Thread.interrupted()
            r to fl
        }
        assertTrue("leave must report the interrupt", fired1)
        assertFalse("leave must clear the interrupt flag", flag1)
        assertEquals(1, wd.interrupts.get())
        val fired2 = w.onThread {
            wd.enter()
            wd.scan() // clock did not move
            wd.leave()
        }
        assertFalse("enter must reset the fired state", fired2)
        assertEquals(1, wd.interrupts.get())
        // After a fired section was left, a second leave() is outside any section: false, and a new interrupt stays.
        val (fired3, flag3) = w.onThread {
            wd.enter()
            clock.addAndGet(STALL_NS)
            wd.scan()
            val first = wd.leave()
            Thread.currentThread().interrupt()
            val second = wd.leave()
            val fl = Thread.currentThread().isInterrupted
            Thread.interrupted() // do not leave the flag on the worker
            (first to second) to fl
        }
        assertTrue("first leave of a fired section reports it", fired3.first)
        assertFalse("second leave is outside any section", fired3.second)
        assertTrue("leave outside a section must keep the interrupt flag", flag3)
    }

    // U20
    // The CHM iterator prefetches the next node, so while the scan is parked inside the first entry's lock (nanoTime()
    // runs under that lock) the second entry is already held by the scan. Both owners close(); the entry whose owner
    // is not blocked is ended at once, so only the hardened close() (inIo = false under the lock) keeps it from firing.
    fun testU20_closeEndsTheSectionForAScanThatStillHoldsTheEntry() {
        val armed = AtomicBoolean(false)
        val first = AtomicBoolean(false)
        val inHook = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val hook = {
            if (armed.get() && first.compareAndSet(false, true)) {
                inHook.countDown()
                gate.await(10, TimeUnit.SECONDS)
            }
        }
        val wd = StallWatchdog(STALL_MS) { hook(); clock.get() }
        watchdogs.add(wd)
        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val closed = CountDownLatch(2)
        val threads = (1..2).map { n ->
            Thread {
                try {
                    wd.open("u20-$n")
                    wd.enter()
                    ready.countDown()
                    go.await(10, TimeUnit.SECONDS)
                    wd.close()
                } catch (_: InterruptedException) {
                } finally {
                    Thread.interrupted()
                    closed.countDown()
                }
            }.also { it.name = "StallWatchdogTest U20 $n"; it.isDaemon = true; it.start() }
        }
        val scanner = Thread { wd.scan() }.also { it.name = "StallWatchdogTest U20 scan"; it.isDaemon = true }
        try {
            assertTrue("workers did not get ready", ready.await(10, TimeUnit.SECONDS))
            clock.addAndGet(100 * STALL_NS)
            armed.set(true)
            scanner.start()
            assertTrue("scan never reached the hook", inHook.await(10, TimeUnit.SECONDS))
            go.countDown()
            waitUntil("both workers unregistered", 10_000) { wd.activeCount() == 0 }
        } finally {
            gate.countDown()
            scanner.join(10_000)
            threads.forEach { it.join(10_000) }
        }
        assertFalse("scan thread did not finish", scanner.isAlive)
        assertTrue("close() did not return on both workers", closed.await(10, TimeUnit.SECONDS))
        assertEquals(1, wd.interrupts.get())
    }

    // U16
    fun testLeaveOutsideASectionKeepsForeignInterrupt() {
        val wd = wd()
        val w = worker(wd)
        w.open()
        val (r, flag) = w.onThread {
            Thread.currentThread().interrupt()
            val r = wd.leave()
            val fl = Thread.currentThread().isInterrupted
            Thread.interrupted()
            r to fl
        }
        assertFalse(r)
        assertTrue("a foreign interrupt must survive leave()", flag)
    }

    // U17
    fun testSectionMethodsAreNoOpsOnUnregisteredThread() {
        val wd = wd()
        val w = worker(wd)
        val r = w.onThread {
            wd.enter()
            wd.relabel("x")
            wd.leave()
        }
        assertFalse(r)
        assertEquals(0, wd.activeCount())
    }

    // U18
    fun testNestedSectionsAreRejected() {
        val wd = wd()
        val w = worker(wd)
        w.open()
        w.onThread {
            wd.enter()
            expectIse("enter in enter") { wd.enter() }
            expectIse("io in enter") { wd.io { } }
            wd.leave()
            expectIse("enter in io") { wd.io { wd.enter() } }
        }
    }

    // U19
    fun testRelabelReplacesTheLabel() {
        val wd = wd()
        val w = worker(wd)
        assertNull(w.onThread { wd.labelOfCurrentThread() })
        w.open("a")
        assertEquals("a", w.onThread { wd.labelOfCurrentThread() })
        w.onThread { wd.relabel("b") }
        assertEquals("b", w.onThread { wd.labelOfCurrentThread() })
    }
}
