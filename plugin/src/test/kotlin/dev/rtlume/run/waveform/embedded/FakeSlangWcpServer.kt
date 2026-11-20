package dev.rtlume.run.waveform.embedded

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/**
 * Stand-in for slang-server's WCP port: loopback, accepts exactly one client.
 * Threads are daemons named `fake-slang-*`; every wait has a deadline.
 *
 * Build with [listening], [delayed] (port known now, listening only after a delay) or
 * [neverListening] (a port nobody listens on).
 */
class FakeSlangWcpServer private constructor(val port: Int, private val listenDelayMillis: Long?) {

    private val lock = Object()
    private var server: ServerSocket? = null
    private var client: Socket? = null
    private val received = ByteArrayOutputStream()
    private var peerEof = false
    private var bindError: IOException? = null
    @Volatile private var stopReading = false
    private var closed = false
    private var clientClosedByFake = false
    private val threads = ArrayList<Thread>()

    private fun startAccepting() {
        val t = Thread({ acceptLoop() }, "fake-slang-accept")
        t.isDaemon = true
        synchronized(lock) { threads.add(t) }
        t.start()
    }

    private fun acceptLoop() {
        try {
            if (listenDelayMillis != null) {
                Thread.sleep(listenDelayMillis)
                var attempt = 0
                while (true) {
                    val ss = ServerSocket()
                    try {
                        ss.reuseAddress = true
                        ss.bind(InetSocketAddress(LOOPBACK, port), 1)
                        bindServer(ss)
                        break
                    } catch (e: IOException) {
                        try {
                            ss.close()
                        } catch (_: IOException) {
                        }
                        synchronized(lock) { bindError = e }
                        if (++attempt >= 10) return
                        Thread.sleep(100)
                    }
                }
            }
            val ss = synchronized(lock) { server } ?: return
            ss.soTimeout = 30_000
            val c = ss.accept()
            c.soTimeout = 30_000
            synchronized(lock) {
                if (closed) {
                    c.close()
                    return
                }
                client = c
                lock.notifyAll()
            }
            readLoop(c)
        } catch (_: InterruptedException) {
        } catch (_: IOException) {
        } finally {
            synchronized(lock) {
                lock.notifyAll()
            }
        }
    }

    private fun bindServer(ss: ServerSocket) {
        synchronized(lock) {
            if (closed) {
                ss.close()
                return
            }
            server = ss
        }
    }

    private fun readLoop(c: Socket) {
        val buf = ByteArray(4096)
        val input = c.getInputStream()
        while (true) {
            if (stopReading) {
                // Not reading: the client's writes back up. Wakes up only through close() interrupting.
                Thread.sleep(50)
                continue
            }
            val n = try {
                input.read(buf)
            } catch (e: IOException) {
                // Only a real EOF/reset counts: not our own close, not the 30 s soTimeout.
                if (e !is SocketTimeoutException && !synchronized(lock) { closed || clientClosedByFake }) markPeerEof()
                throw e
            }
            if (n < 0) {
                markPeerEof()
                return
            }
            synchronized(lock) {
                received.write(buf, 0, n)
                lock.notifyAll()
            }
        }
    }

    private fun markPeerEof() {
        synchronized(lock) {
            peerEof = true
            lock.notifyAll()
        }
    }

    /** The last bind failure of [delayed], if any (stays set even if a later attempt bound). */
    fun bindError(): IOException? = synchronized(lock) { bindError }

    /** Stops reading from the client, so its writes eventually block. */
    fun stopReading() {
        stopReading = true
    }

    /** Closes the accepted connection with an RST (SO_LINGER 0). */
    fun resetClient() {
        val c = synchronized(lock) {
            clientClosedByFake = true
            client
        }
        try {
            c?.setSoLinger(true, 0)
            c?.close()
        } catch (_: IOException) {
        }
    }

    /** True once the client connected. */
    fun awaitAccepted(timeoutMillis: Long): Boolean = awaitCondition(timeoutMillis) { client != null }

    /** Sends [json] as UTF-8 plus the `\0` terminator. */
    fun sendFrame(json: String) = sendRaw(WcpFrameDecoder.encode(json))

    /** Sends [bytes] as one `write`, for split and partial messages. Throws if there is no client. */
    fun sendRaw(bytes: ByteArray) {
        val c = synchronized(lock) { client } ?: throw IOException("no client")
        val out = c.getOutputStream()
        out.write(bytes)
        out.flush()
    }

    /** Every complete message received so far (split on `\0`, decoded as UTF-8). */
    fun received(): List<String> {
        val bytes = rawReceived()
        val out = ArrayList<String>()
        var start = 0
        for (i in bytes.indices) {
            if (bytes[i] == 0.toByte()) {
                out.add(String(bytes, start, i - start, Charsets.UTF_8))
                start = i + 1
            }
        }
        return out
    }

    /** Every byte received so far, terminators included. */
    fun rawReceived(): ByteArray = synchronized(lock) { received.toByteArray() }

    fun awaitReceived(count: Int, timeoutMillis: Long): Boolean =
        awaitCondition(timeoutMillis) { received.toByteArray().count { it == 0.toByte() } >= count }

    /** True only once a read from the client socket hit EOF or reset; fake-side failures do not count. */
    fun awaitPeerClosed(timeoutMillis: Long): Boolean = awaitCondition(timeoutMillis) { peerEof }

    /** Closes the accepted connection only. */
    fun closeClient() {
        val c = synchronized(lock) {
            clientClosedByFake = true
            client
        }
        try {
            c?.close()
        } catch (_: IOException) {
        }
    }

    /** Idempotent. Closes everything and interrupts the helper threads. */
    fun close() {
        val ts: List<Thread>
        synchronized(lock) {
            if (closed) return
            closed = true
            ts = ArrayList(threads)
            try {
                server?.close()
            } catch (_: IOException) {
            }
            try {
                client?.close()
            } catch (_: IOException) {
            }
            lock.notifyAll()
        }
        ts.forEach { it.interrupt() }
    }

    private fun awaitCondition(timeoutMillis: Long, cond: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        synchronized(lock) {
            while (!cond()) {
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left <= 0) return false
                lock.wait(left)
            }
            return true
        }
    }

    companion object {
        private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        private fun freePort(): Int =
            ServerSocket(0, 1, LOOPBACK).use { it.localPort }

        /** Listening right away. */
        fun listening(): FakeSlangWcpServer {
            val ss = ServerSocket(0, 1, LOOPBACK)
            return FakeSlangWcpServer(ss.localPort, null).also {
                it.server = ss
                it.startAccepting()
            }
        }

        /** [port] is known now; the server only starts listening after [delayMillis]. */
        fun delayed(delayMillis: Long): FakeSlangWcpServer =
            FakeSlangWcpServer(freePort(), delayMillis).also { it.startAccepting() }

        /** A port with nobody listening (no threads started). */
        fun neverListening(): FakeSlangWcpServer = FakeSlangWcpServer(freePort(), null)
    }
}
