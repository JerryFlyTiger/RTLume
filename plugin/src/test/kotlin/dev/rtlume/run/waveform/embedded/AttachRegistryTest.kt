package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import dev.rtlume.run.waveform.embedded.AttachRegistry.Result

class AttachRegistryTest : TestCase() {

    fun testTokenShape() {
        val t = AttachRegistry().register { true }
        assertTrue(t, Regex("[0-9a-f]{32}").matches(t))
    }

    fun testUnknownTokenCallsNoHandler() {
        val r = AttachRegistry()
        val calls = AtomicInteger()
        r.register { calls.incrementAndGet(); true }
        assertEquals(Result.UNKNOWN_TOKEN, r.attach("0".repeat(32), 1234))
        assertEquals(Result.UNKNOWN_TOKEN, r.attach("", 1234))
        assertEquals(0, calls.get())
    }

    fun testHandlerResultMapsAndPortPassed() {
        val r = AttachRegistry()
        var seen = -1
        val t1 = r.register { seen = it; true }
        assertEquals(Result.EMBEDDED, r.attach(t1, 4321))
        assertEquals(4321, seen)
        val t2 = r.register { seen = it; false }
        assertEquals(Result.EXTERNAL, r.attach(t2, 99))
        assertEquals(99, seen)
    }

    fun testSecondAttachIsExternalWithoutHandler() {
        val r = AttachRegistry()
        val calls = AtomicInteger()
        val t = r.register { calls.incrementAndGet(); true }
        assertEquals(Result.EMBEDDED, r.attach(t, 1))
        assertEquals(Result.EXTERNAL, r.attach(t, 1))
        assertEquals(1, calls.get())
    }

    fun testHandlerThrowingIsExternal() {
        val r = AttachRegistry()
        val calls = AtomicInteger()
        val t = r.register { calls.incrementAndGet(); throw IllegalStateException("boom") }
        assertEquals(Result.EXTERNAL, r.attach(t, 1))
        assertEquals(Result.EXTERNAL, r.attach(t, 1))
        assertEquals(1, calls.get())
    }

    fun testUnregister() {
        val r = AttachRegistry()
        val t = r.register { true }
        r.unregister(t)
        r.unregister(t)
        assertEquals(Result.UNKNOWN_TOKEN, r.attach(t, 1))
    }

    fun testTokensAreIndependent() {
        val r = AttachRegistry()
        val a = AtomicInteger()
        val b = AtomicInteger()
        val ta = r.register { a.incrementAndGet(); true }
        val tb = r.register { b.incrementAndGet(); false }
        assertEquals(Result.EMBEDDED, r.attach(ta, 1))
        assertEquals(Result.EXTERNAL, r.attach(tb, 1))
        r.unregister(ta)
        assertEquals(Result.EXTERNAL, r.attach(tb, 1))
        assertEquals(1, a.get())
        assertEquals(1, b.get())
    }

    fun testConcurrentAttachCallsHandlerOnce() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(50) { round ->
                val r = AttachRegistry()
                val calls = AtomicInteger()
                val t = r.register { calls.incrementAndGet(); true }
                val ready = CountDownLatch(2)
                val go = CountDownLatch(1)
                val futures = (1..2).map {
                    pool.submit<Result> {
                        ready.countDown()
                        go.await(5, TimeUnit.SECONDS)
                        r.attach(t, 1)
                    }
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                go.countDown()
                val results = futures.map { it.get(5, TimeUnit.SECONDS) }
                assertEquals("round $round", 1, calls.get())
                assertEquals("round $round", 1, results.count { it == Result.EMBEDDED })
                assertEquals("round $round", 1, results.count { it == Result.EXTERNAL })
            }
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}
