package dev.rtlume.run.waveform.embedded

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Two-way channel to one viewer page. IDE to page goes through [send] and the page's long [poll];
 * page to IDE goes through [up], [ready] and [log]. No HTTP and no IntelliJ platform here.
 *
 * Messages stay queued after delivery until a later [poll] confirms them through its `requested`
 * argument, so a message handed to a dead connection is not lost. Sequence numbers start at 1,
 * grow monotonically and never reset (not even on [ready]). Each [ready] consumes one seq, so any
 * poll issued before a ready is below the new base.
 *
 * The [Listener] is never called while the internal lock is held, and an exception from it
 * propagates to the caller (the state change of [ready] is already done by then).
 *
 * A [poll] whose `requested` is below the base of the last [ready] answers [PollResult.Superseded]
 * at once (it belongs to a stale page: its `requested` is at most the old last seq, and [ready]
 * moved past that); a `requested` above the last issued seq is clamped to it.
 */
class ViewerChannel internal constructor(
    val vt: String,
    private val listener: Listener,
    private val pollTimeoutMillis: Long = POLL_TIMEOUT_MILLIS,
    private val maxQueue: Int = MAX_QUEUE,
) {
    /**
     * Callbacks run outside the lock. When [close] races with [up], [ready] or [log], the listener
     * may still be called after the close, once per call already in flight; it must tolerate an already closed vt.
     */
    interface Listener {
        fun onReady(vt: String)
        fun onMessage(vt: String, json: String)
        fun onLog(vt: String, text: String)
    }

    sealed interface PollResult {
        data class Messages(val next: Long, val messages: List<String>) : PollResult
        object Superseded : PollResult
        object Closed : PollResult
    }

    private class Entry(val seq: Long, val json: String)

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val queue = ArrayDeque<Entry>()
    private var lastSeq = 0L
    private var readyBase = 0L
    private var accepting = false
    private var closed = false
    private var pollerCounter = 0L
    private var currentPoller = 0L
    private var logCount = 0
    private var dropped = 0L
    private var gated = 0L

    val isClosed: Boolean get() = lock.withLock { closed }
    val droppedCount: Long get() = lock.withLock { dropped }
    val gatedCount: Long get() = lock.withLock { gated }

    /** IDE to page. Never throws. */
    fun send(json: String) {
        lock.withLock {
            if (closed) return
            if (!accepting) {
                gated++
                return
            }
            if (queue.size >= maxQueue) {
                dropped++
                return
            }
            lastSeq++
            queue.addLast(Entry(lastSeq, json))
            changed.signalAll()
        }
    }

    /** Opens the gate that [ready] closed. */
    fun accept() {
        lock.withLock {
            if (closed) return
            accepting = true
        }
    }

    /**
     * The page says it is (re)loaded: reset the queue and close the gate. Returns the base seq.
     * Each ready consumes one seq (no message uses it), so any poll issued before this ready has
     * `requested` below the new base and is answered [PollResult.Superseded]. Once closed it
     * returns the last seq without changing anything.
     */
    fun ready(): Long {
        val base = lock.withLock {
            if (closed) return lastSeq
            queue.clear()
            accepting = false
            currentPoller = ++pollerCounter
            lastSeq++
            readyBase = lastSeq
            changed.signalAll()
            lastSeq
        }
        listener.onReady(vt)
        return base
    }

    @Throws(InterruptedException::class)
    fun poll(requested: Long): PollResult {
        require(requested >= 0) { "requested must be >= 0: $requested" }
        lock.lockInterruptibly()
        try {
            if (closed) return PollResult.Closed
            // A stale page (older than the last ready) must not take over from the new page's poll.
            if (requested < readyBase) return PollResult.Superseded
            // A seq the IDE never issued counts as "everything so far".
            val after = minOf(requested, lastSeq)
            val me = ++pollerCounter
            currentPoller = me
            changed.signalAll()
            while (queue.isNotEmpty() && queue.first().seq <= after) queue.removeFirst()
            var remaining = TimeUnit.MILLISECONDS.toNanos(pollTimeoutMillis)
            val deadline = System.nanoTime() + remaining
            try {
                while (true) {
                    if (closed) return PollResult.Closed
                    if (currentPoller != me) return PollResult.Superseded
                    val batch = queue.filter { it.seq > after }.take(MAX_BATCH)
                    if (batch.isNotEmpty()) {
                        return PollResult.Messages(batch.last().seq, batch.map { it.json })
                    }
                    if (remaining <= 0) return PollResult.Messages(after, emptyList())
                    remaining = changed.awaitNanos(remaining)
                    remaining = minOf(remaining, deadline - System.nanoTime())
                }
            } finally {
                if (currentPoller == me) currentPoller = 0
            }
        } finally {
            lock.unlock()
        }
    }

    /** Page to IDE. Not gated: filtering is the core's job. */
    fun up(json: String) {
        if (isClosed) return
        listener.onMessage(vt, json)
    }

    fun log(text: String) {
        val clean = lock.withLock {
            if (closed || logCount >= MAX_LOGS) return
            logCount++
            sanitize(text)
        }
        listener.onLog(vt, clean)
    }

    fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            queue.clear()
            currentPoller = 0
            changed.signalAll()
        }
    }

    private fun sanitize(text: String): String {
        val cut = if (text.length > MAX_LOG_CHARS) text.substring(0, MAX_LOG_CHARS) else text
        val sb = StringBuilder(cut.length)
        for (c in cut) sb.append(if (Character.isISOControl(c)) ' ' else c)
        return sb.toString()
    }

    companion object {
        const val POLL_TIMEOUT_MILLIS = 20_000L
        const val MAX_QUEUE = 1024
        const val MAX_BATCH = 64
        const val MAX_LOGS = 20
        const val MAX_LOG_CHARS = 2000
    }
}
