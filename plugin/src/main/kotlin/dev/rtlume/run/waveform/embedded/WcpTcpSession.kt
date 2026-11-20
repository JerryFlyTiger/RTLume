package dev.rtlume.run.waveform.embedded

import com.intellij.openapi.diagnostic.Logger
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One TCP connection to slang-server's WCP port: connect with retry, framed reads, paced writes.
 * Knows nothing about the bridge core or HTTP.
 *
 * [send] runs on the bridge's serial thread, so it never throws and never blocks: it only
 * enqueues, and a writer thread does the I/O. slang reads one message per `recv`, so the writer
 * pauses [Timings.writeGapMillis] after every message.
 *
 * After [start], [Events.onClosed] fires exactly once, on the reader thread, and never before the
 * last [Events.onMessage]. The session never reconnects.
 */
class WcpTcpSession(
    private val port: Int,
    private val events: Events,
    private val timings: Timings = Timings(),
    private val maxMessageBytes: Int = WcpFrameDecoder.DEFAULT_MAX_MESSAGE_BYTES,
    private val maxWriteQueue: Int = 1024,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) : SlangLink {

    data class Timings(
        val connectRetryMillis: Long = 25,
        val connectTimeoutMillis: Long = 2_000,
        val greetingTimeoutMillis: Long = 5_000,
        val writeGapMillis: Long = 50,
    )

    enum class CloseReason { CONNECT_FAILED, NO_GREETING, EOF, IO_ERROR, FRAME_TOO_LARGE, CLOSED_BY_OWNER }

    interface Events {
        fun onMessage(json: String)
        fun onClosed(reason: CloseReason)
    }

    private val lock = Any()
    private var started = false
    private var closed = false
    private var ownerClosed = false
    private var socket: Socket? = null
    private var readerThread: Thread? = null
    private var writerThread: Thread? = null

    private val queue = LinkedBlockingQueue<ByteArray>(maxWriteQueue)
    private val dropped = AtomicInteger()
    private val closedFired = AtomicBoolean()

    @Volatile
    private var noDelayObserved = false

    val droppedCount: Int get() = dropped.get()

    /** Class name of the IOException that ended the read loop, if any (diagnostics and tests). */
    @Volatile
    internal var lastIoErrorClass: String? = null
        private set

    /** What the connected socket reports for TCP_NODELAY (false until connected). */
    internal val tcpNoDelay: Boolean get() = noDelayObserved

    fun start() {
        synchronized(lock) {
            if (started || closed) return
            started = true
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timings.connectTimeoutMillis)
            val t = Thread({ runReader(deadline) }, "RTLume WCP reader")
            t.isDaemon = true
            readerThread = t
            t.start()
        }
    }

    override fun send(json: String) {
        try {
            val frame = WcpFrameDecoder.encode(json)
            if (synchronized(lock) { closed }) return
            if (!queue.offer(frame)) {
                dropped.incrementAndGet()
                LOG.debug("WCP write queue full, message dropped")
            }
        } catch (e: Throwable) {
            LOG.warn("WCP send failed", e)
        }
    }

    fun close() {
        try {
            synchronized(lock) {
                if (closed) return
                closed = true
                ownerClosed = true
                closeSocketLocked()
                readerThread?.interrupt()
                writerThread?.interrupt()
            }
        } catch (e: Throwable) {
            LOG.warn("WCP close failed", e)
        }
    }

    private fun closeSocketLocked() {
        try {
            socket?.close()
        } catch (_: IOException) {
        }
    }

    private fun runReader(connectDeadline: Long) {
        var reason: CloseReason = CloseReason.IO_ERROR
        try {
            reason = connectAndRead(connectDeadline)
        } catch (_: InterruptedException) {
            reason = CloseReason.CLOSED_BY_OWNER
        } catch (e: Throwable) {
            LOG.warn("WCP reader failed", e)
        } finally {
            synchronized(lock) {
                closed = true
                closeSocketLocked()
                writerThread?.interrupt()
                if (ownerClosed) reason = CloseReason.CLOSED_BY_OWNER
            }
            Thread.interrupted()
            LOG.info("WCP session closed: $reason" + (lastIoErrorClass?.takeIf { reason == CloseReason.IO_ERROR }?.let { " ($it)" } ?: ""))
            if (closedFired.compareAndSet(false, true)) {
                try {
                    events.onClosed(reason)
                } catch (e: Exception) {
                    LOG.warn("WCP onClosed handler failed", e)
                }
            }
        }
    }

    private fun connectAndRead(connectDeadline: Long): CloseReason {
        val s = connect(connectDeadline) ?: return if (isOwnerClosed()) CloseReason.CLOSED_BY_OWNER else CloseReason.CONNECT_FAILED
        LOG.info("WCP connected to port $port")
        try {
            s.tcpNoDelay = true
            noDelayObserved = s.tcpNoDelay
        } catch (e: IOException) {
            // close() raced the connect and closed s (a real setsockopt failure also lands here): same outcome as a read failure, no WARN.
            lastIoErrorClass = e.javaClass.name
            return CloseReason.IO_ERROR
        }
        synchronized(lock) {
            if (closed) {
                s.close()
                return CloseReason.CLOSED_BY_OWNER
            }
            val w = Thread({ runWriter(s) }, "RTLume WCP writer")
            w.isDaemon = true
            writerThread = w
            w.start()
        }
        return readLoop(s)
    }

    private fun isOwnerClosed() = synchronized(lock) { ownerClosed }

    /** Returns a connected socket, or null on timeout or owner close. Failed sockets are closed. */
    private fun connect(deadline: Long): Socket? {
        val address = InetSocketAddress(LOOPBACK_V4, port)
        while (true) {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            val s = Socket()
            // Publish before connecting so close() can abort an in-flight connect.
            val publish = synchronized(lock) {
                if (closed) false else { socket = s; true }
            }
            if (!publish) {
                try {
                    s.close()
                } catch (_: IOException) {
                }
                return null
            }
            try {
                s.connect(address, maxOf(1L, remainingMs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                // TCP self-connect: retrying a dead ephemeral port can connect the socket to itself.
                if (s.localPort != port) return s
            } catch (_: IOException) {
            }
            synchronized(lock) { if (socket === s) socket = null }
            try {
                s.close()
            } catch (_: IOException) {
            }
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (left <= 0) return null
            Thread.sleep(minOf(timings.connectRetryMillis, left))
        }
    }

    private fun readLoop(s: Socket): CloseReason {
        val decoder = WcpFrameDecoder(maxMessageBytes)
        val buf = ByteArray(8192)
        val greetingDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timings.greetingTimeoutMillis)
        var greeted = false
        try {
            val input = s.getInputStream()
            while (true) {
                if (!greeted) {
                    val left = TimeUnit.NANOSECONDS.toMillis(greetingDeadline - System.nanoTime())
                    if (left < 1) return CloseReason.NO_GREETING
                    s.soTimeout = left.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
                val n = input.read(buf)
                if (n < 0) return CloseReason.EOF
                val messages = decoder.feed(buf, n)
                val firstBatch = messages.isNotEmpty() && !greeted
                if (firstBatch) greeted = true
                for (m in messages) {
                    if (isOwnerClosed()) return CloseReason.CLOSED_BY_OWNER
                    try {
                        events.onMessage(m)
                    } catch (e: Exception) {
                        LOG.warn("WCP onMessage handler failed", e)
                    }
                }
                if (decoder.isFailed) return CloseReason.FRAME_TOO_LARGE
                // After delivery: a failing setter must not lose the decoded messages.
                if (firstBatch) s.soTimeout = 0
            }
        } catch (_: SocketTimeoutException) {
            return CloseReason.NO_GREETING
        } catch (e: IOException) {
            lastIoErrorClass = e.javaClass.name
            return CloseReason.IO_ERROR
        }
    }

    private fun runWriter(s: Socket) {
        try {
            val out = s.getOutputStream()
            while (true) {
                val frame = queue.take()
                out.write(frame)
                out.flush()
                pause(timings.writeGapMillis)
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            // Closing the socket ends the reader, which reports the close.
            if (e !is IOException) LOG.warn("WCP writer failed", e)
            synchronized(lock) { closeSocketLocked() }
        }
    }

    private companion object {
        val LOG = Logger.getInstance(WcpTcpSession::class.java)

        /** slang listens on IPv4 only; getLoopbackAddress() is ::1 under preferIPv6Addresses. */
        val LOOPBACK_V4: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
