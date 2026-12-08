package dev.rtlume.lsp.encoding

import com.intellij.openapi.diagnostic.Logger
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.stream.Stream

/**
 * Wraps the real server [delegate] so that every LSP message crossing its stdio pipes passes through
 * [transcoder] (PLAN.md M10-1: slang-server speaks UTF-8 byte columns, the platform UTF-16).
 *
 * - [getOutputStream]: framed on the *caller's* thread; each complete body is converted and written
 *   to the real stdin synchronously.
 * - [getInputStream]: one daemon thread reads the real stdout, converts, and hands the re-framed bytes
 *   to a blocking-queue stream. Deliberately not a `PipedInputStream`: that throws "Write end dead"
 *   once the writer thread ends.
 * - Everything else (`pid`, `toHandle`, `descendants`, `destroy*`, `waitFor`, ...) is delegated, so the
 *   platform's process-tree kill (`OSProcessUtil.killProcessTree`, which goes through `process.pid()`
 *   and `ProcessHandle`) still reaches the real server.
 * - [getErrorStream]: the real stderr wrapped once in [StderrRepeatCollapser], which folds runs of identical
 *   lines (slang spins on `WCP select() failure` for tens of MB when the viewer closes early).
 * - Any framing error or unexpected exception in either direction: log, `destroyForcibly()` the real
 *   process and end the returned stream, so the platform sees an ordinary server exit.
 */
class LspTranscodingProcess(
    private val delegate: Process,
    private val transcoder: LspPositionTranscoder = LspPositionTranscoder(),
) : Process() {

    @Volatile
    private var failed = false

    private val stdoutQueue: BlockingQueue<ByteArray> = LinkedBlockingQueue()
    private val clientToServerFramer = LspMessageFramer()
    private val serverToClientFramer = LspMessageFramer()
    private val stdinLock = Any()

    private val outStream = object : OutputStream() {
        private val real = delegate.outputStream

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            synchronized(stdinLock) {
                if (failed) throw IOException("LSP transcoder failed; server was killed")
                try {
                    for (body in clientToServerFramer.feed(b, off, len)) {
                        real.write(LspMessageFramer.frame(transcoder.clientToServer(body)))
                    }
                } catch (e: IOException) {
                    throw e
                } catch (e: Exception) {
                    fail("client->server", e)
                    throw IOException("LSP transcoder failed: ${e.message}", e)
                }
            }
        }

        override fun flush() = synchronized(stdinLock) { real.flush() }

        override fun close() = synchronized(stdinLock) { real.close() }
    }

    private val inStream = object : InputStream() {
        private var current: ByteArray = EMPTY
        private var pos = 0
        private var eof = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val n = minOf(len, current.size - pos)
            System.arraycopy(current, pos, b, off, n)
            pos += n
            return n
        }

        override fun available(): Int {
            val rest = current.size - pos
            if (rest > 0) return rest
            // `current` is drained: count the next queued chunk (never blocks; the EOF marker is empty).
            return stdoutQueue.peek()?.size ?: 0
        }

        private fun fill(): Boolean {
            while (pos >= current.size) {
                if (eof) return false
                val next = stdoutQueue.take()
                if (next === EOF) {
                    eof = true
                    stdoutQueue.offer(EOF) // keep EOF sticky for other readers
                    return false
                }
                current = next
                pos = 0
            }
            return true
        }
    }

    // Built once: the platform polls stderr through this object; a fresh wrapper per call would lose line state.
    private val errStream: InputStream = StderrRepeatCollapser(delegate.errorStream)

    init {
        val pump = Thread({ pumpStdout() }, "RTLume slang-server stdout transcoder")
        pump.isDaemon = true
        pump.start()
    }

    private fun pumpStdout() {
        try {
            val real = delegate.inputStream
            val buf = ByteArray(8192)
            while (true) {
                val n = real.read(buf)
                if (n < 0) break
                for (body in serverToClientFramer.feed(buf, 0, n)) {
                    stdoutQueue.put(LspMessageFramer.frame(transcoder.serverToClient(body)))
                }
            }
        } catch (e: IOException) {
            // Real stdout closed under us (process killed / destroyed): plain end of stream.
            LOG.debug("server stdout read ended", e)
        } catch (e: Exception) {
            fail("server->client", e)
        } finally {
            stdoutQueue.offer(EOF)
        }
    }

    private fun fail(direction: String, cause: Throwable) {
        failed = true
        LOG.warn("RTLume LSP position transcoder failed ($direction); killing slang-server", cause)
        // Snapshot first: a proxy-style server could respawn children once its own process is gone.
        val descendants = try {
            delegate.descendants().toList()
        } catch (e: Exception) {
            LOG.debug("could not enumerate server descendants", e)
            emptyList()
        }
        delegate.destroyForcibly()
        descendants.forEach { it.destroyForcibly() }
        stdoutQueue.offer(EOF)
    }

    override fun getOutputStream(): OutputStream = outStream

    override fun getInputStream(): InputStream = inStream

    override fun getErrorStream(): InputStream = errStream

    override fun waitFor(): Int = delegate.waitFor()

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = delegate.waitFor(timeout, unit)

    override fun exitValue(): Int = delegate.exitValue()

    override fun destroy() = delegate.destroy()

    override fun destroyForcibly(): Process {
        delegate.destroyForcibly()
        return this
    }

    override fun supportsNormalTermination(): Boolean = delegate.supportsNormalTermination()

    override fun isAlive(): Boolean = delegate.isAlive

    override fun pid(): Long = delegate.pid()

    override fun toHandle(): ProcessHandle = delegate.toHandle()

    override fun info(): ProcessHandle.Info = delegate.info()

    override fun children(): Stream<ProcessHandle> = delegate.children()

    override fun descendants(): Stream<ProcessHandle> = delegate.descendants()

    override fun onExit(): CompletableFuture<Process> = delegate.onExit().thenApply { this }

    private companion object {
        val LOG = Logger.getInstance(LspTranscodingProcess::class.java)
        val EMPTY = ByteArray(0)
        val EOF = ByteArray(0)
    }
}
