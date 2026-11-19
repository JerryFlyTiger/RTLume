package dev.rtlume.run.waveform.embedded

import com.intellij.openapi.diagnostic.Logger
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * No-progress watchdog for worker threads that do blocking client I/O (the JDK `HttpServer` has no I/O timeouts).
 *
 * A worker thread registers with [open] and unregisters with [close]. A watched section is marked with [io], or
 * with the non-lexical pair [enter]/[leave]; code outside a section (long polls, listeners) is exempt.
 * A section counts as stalled when at least the stall timeout has passed since it was entered or since the last
 * [progress] call. A caller that never calls [progress] inside a section therefore gets a wall-clock cap for the
 * whole section.
 * The watchdog then interrupts the worker thread, at most once per section and only while the thread is still in
 * that same section (checked under the entry lock), so a late interrupt cannot hit a later request.
 *
 * When [io] or [leave] leaves a section that the watchdog interrupted, it clears the thread's interrupt flag; [io]
 * also throws [StalledException] if the block returned normally. An exception thrown by the block is passed through
 * unchanged. Interrupts from anyone else (e.g. `shutdownNow`) are neither cleared nor converted, with one exception:
 * a foreign interrupt that is still pending when a section the watchdog fired on is left is cleared together with
 * the watchdog's own (the flag is a single bit, so one that arrived earlier in the section goes too).
 *
 * Known limitation: this stops one connection from holding a thread forever. A local process that keeps
 * reconnecting can still occupy the whole pool; that is not handled here.
 */
internal class StallWatchdog(
    internal val stallTimeoutMillis: Long,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /** Thrown on leaving an io section that this watchdog interrupted. */
    class StalledException(label: String) : IOException("stalled client I/O ($label)")

    private class Entry(val thread: Thread, var label: String) {
        var since: Long = 0L
        var inIo: Boolean = false
        var fired: Boolean = false
    }

    private val stallNanos: Long
    private val entries = ConcurrentHashMap<Thread, Entry>()
    private var timer: ScheduledThreadPoolExecutor? = null

    /** Number of interrupts issued; for tests. */
    val interrupts = AtomicInteger()

    init {
        require(stallTimeoutMillis > 0) { "stallTimeoutMillis must be positive: $stallTimeoutMillis" }
        stallNanos = TimeUnit.MILLISECONDS.toNanos(stallTimeoutMillis)
    }

    /** Registers the current thread; [label] goes to the log only. */
    fun open(label: String) {
        val t = Thread.currentThread()
        val prev = entries.putIfAbsent(t, Entry(t, label))
        check(prev == null) { "thread already registered (missing close): ${t.name}" }
    }

    /**
     * Unregisters the current thread, then ends any open section under the entry lock; once `close` has returned,
     * a scan that still holds the removed entry cannot interrupt this thread.
     */
    fun close() {
        val e = entries.remove(Thread.currentThread()) ?: return
        synchronized(e) { e.inIo = false }
    }

    /** Enters a watched section on the current thread. No-op for an unregistered thread. */
    fun enter() {
        val e = entries[Thread.currentThread()] ?: return
        synchronized(e) {
            check(!e.inIo) { "nested io section" }
            e.inIo = true
            e.fired = false
            e.since = nanoTime()
        }
    }

    /**
     * Leaves the current thread's section. Returns true when the watchdog interrupted it; the interrupt flag is
     * cleared in that case. Returns false and touches nothing when the thread is unregistered or not in a section.
     */
    fun leave(): Boolean {
        val e = entries[Thread.currentThread()] ?: return false
        val fired: Boolean
        synchronized(e) {
            if (!e.inIo) return false
            e.inIo = false
            fired = e.fired
        }
        if (fired) Thread.interrupted()
        return fired
    }

    /** Label of the current thread's entry, or null when unregistered; for tests. */
    internal fun labelOfCurrentThread(): String? {
        val e = entries[Thread.currentThread()] ?: return null
        return synchronized(e) { e.label }
    }

    /** Replaces the log label of the current thread's entry. No-op for an unregistered thread. */
    fun relabel(label: String) {
        val e = entries[Thread.currentThread()] ?: return
        synchronized(e) { e.label = label }
    }

    /** Runs [block] as a watched section of the current thread. */
    fun <T> io(block: () -> T): T {
        val e = entries[Thread.currentThread()] ?: return block()
        enter()
        var result: T? = null
        var thrown: Throwable? = null
        try {
            result = block()
        } catch (t: Throwable) {
            thrown = t
        }
        var label: String
        synchronized(e) { label = e.label }
        val fired = leave()
        if (thrown != null) throw thrown
        if (fired) throw StalledException(label)
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    /** Restarts the stall clock of the current thread's section. */
    fun progress() {
        val e = entries[Thread.currentThread()] ?: return
        synchronized(e) {
            if (e.inIo && !e.fired) e.since = nanoTime()
        }
    }

    /** Interrupts every registered thread whose section stalled. */
    internal fun scan() {
        var labels: MutableList<String>? = null
        for (e in entries.values) {
            synchronized(e) {
                if (e.inIo && !e.fired && nanoTime() - e.since >= stallNanos) {
                    e.fired = true
                    e.thread.interrupt()
                    interrupts.incrementAndGet()
                    (labels ?: mutableListOf<String>().also { labels = it }).add(e.label)
                }
            }
        }
        labels?.forEach { LOG.info("Surfer HTTP: interrupted a stalled exchange ($it)") }
    }

    /** Registered threads; for tests. */
    internal fun activeCount(): Int = entries.size

    /** Starts a daemon thread named [threadName] that calls [scan] periodically. No-op when already running. */
    @Synchronized
    fun startTimer(threadName: String) {
        if (timer != null) return
        val ex = ScheduledThreadPoolExecutor(1) { r -> Thread(r, threadName).also { it.isDaemon = true } }
        val period = (stallTimeoutMillis / 4).coerceIn(10L, 1000L)
        ex.scheduleWithFixedDelay({
            try {
                scan()
            } catch (t: Throwable) {
                LOG.warn("Surfer HTTP: watchdog scan failed", t)
            }
        }, period, period, TimeUnit.MILLISECONDS)
        timer = ex
    }

    @Synchronized
    fun stopTimer() {
        timer?.shutdownNow()
        timer = null
    }

    private companion object {
        private val LOG = Logger.getInstance(StallWatchdog::class.java)
    }
}
