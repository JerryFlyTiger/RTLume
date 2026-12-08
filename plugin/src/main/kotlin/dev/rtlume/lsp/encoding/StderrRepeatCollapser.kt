package dev.rtlume.lsp.encoding

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Objects

/**
 * Wraps slang's raw stderr and collapses runs of byte-identical consecutive lines.
 *
 * Why: when the waveform viewer closes its connection inside slang's 2 s WCP greeting window, slang spins
 * until the greeting times out. Measured: 20-34 MB (480k-810k lines) in 1.8 s, every line the same
 * `WCP select() failure: Bad file descriptor`, nothing interleaved. The platform's
 * `LspServerProcessListener.onTextAvailable` forwards every stderr chunk to `Logger.info` without any limit,
 * so each occurrence added about 34 MB to idea.log and rotated all older logs out. Under darkfield the slang
 * stderr is inherited, so it goes through the same stream.
 *
 * Rules (byte based, no decoding; a line ends at and includes `\n`, a `\r` before it is part of the line):
 * - The first occurrence of a line is passed through unchanged. [SlangWcpSentinel] therefore still sees every
 *   distinct line, and its decisions do not change: for one repeated line the first copy already set the state.
 * - A line byte-identical to the previous complete line is swallowed and counted. Only consecutive repeats
 *   are folded; `a b a` is left alone.
 * - On a different line, or at EOF, a pending count is written first as `[RTLume] previous line repeated N more times`.
 *   Every [repeatLimit] swallowed lines the count is also flushed, so an endless spin still leaves a trace in the log.
 * - The marker starts with `[RTLume]` and never contains the original line, so it cannot match any
 *   sentinel prefix (`WCP `, `Problem `, `INFO: Server started with pid:`) or stop phrase.
 * - A line longer than [maxLine] bytes without `\n` is emitted as is in pieces, takes no part in comparison, and the
 *   previous-line memory is cleared (bounds memory on newline-free output). The tail of such a line (the bytes
 *   up to its `\n`) is also emitted as is and does not set the previous-line memory, so the line after it is
 *   never folded into it.
 *
 * Blocking: a partial line is held back until `\n` or EOF. `read` returns buffered output at once, otherwise it
 * reads from the underlying stream until something can be emitted. `available()` never promises more than a
 * following `read` can deliver without blocking.
 */
internal class StderrRepeatCollapser(
    private val source: InputStream,
    private val repeatLimit: Int = REPEAT_LIMIT,
    private val maxLine: Int = MAX_LINE,
) : InputStream() {

    private val chunk = ByteArray(8192)
    private val line = ByteArrayOutputStream()
    private var previous: ByteArray? = null
    private var repeats = 0
    private val out = ByteArrayOutputStream()
    private var current = ByteArray(0)
    private var pos = 0
    private var eof = false
    private var inOverlong = false

    @Synchronized
    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    @Synchronized
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        Objects.checkFromIndexSize(off, len, b.size)
        if (len == 0) return 0
        while (!refill()) {
            if (eof) return -1
            val n = source.read(chunk, 0, chunk.size)
            if (n < 0) finish() else process(chunk, n)
        }
        val n = minOf(len, current.size - pos)
        System.arraycopy(current, pos, b, off, n)
        pos += n
        return n
    }

    @Synchronized
    override fun available(): Int {
        if (buffered() == 0 && !eof) {
            val under = source.available()
            if (under > 0) {
                val n = source.read(chunk, 0, minOf(under, chunk.size))
                if (n < 0) finish() else process(chunk, n)
            }
        }
        return buffered()
    }

    override fun close() = source.close()

    private fun buffered(): Int = (current.size - pos) + out.size()

    /** True when `current` has unread bytes (moving pending output into it first). */
    private fun refill(): Boolean {
        if (pos >= current.size && out.size() > 0) {
            current = out.toByteArray()
            out.reset()
            pos = 0
        }
        return pos < current.size
    }

    private fun process(buf: ByteArray, n: Int) {
        for (i in 0 until n) {
            val c = buf[i]
            line.write(c.toInt())
            if (c == NL) {
                endLine()
            } else if (line.size() > maxLine) {
                flushRepeats()
                line.writeTo(out)
                line.reset()
                previous = null
                inOverlong = true
            }
        }
    }

    private fun endLine() {
        val bytes = line.toByteArray()
        line.reset()
        if (inOverlong) {
            // tail of an overlong line: emit as is, never compared, previous stays null
            inOverlong = false
            out.write(bytes)
            return
        }
        val prev = previous
        if (prev != null && prev.contentEquals(bytes)) {
            repeats++
            if (repeats >= repeatLimit) flushRepeats()
            return
        }
        flushRepeats()
        out.write(bytes)
        previous = bytes
    }

    private fun flushRepeats() {
        if (repeats > 0) {
            out.write("[RTLume] previous line repeated $repeats more times\n".toByteArray(Charsets.UTF_8))
            repeats = 0
        }
    }

    private fun finish() {
        eof = true
        flushRepeats()
        line.writeTo(out)
        line.reset()
    }

    internal companion object {
        const val REPEAT_LIMIT = 1_000_000
        const val MAX_LINE = 64 * 1024
        private const val NL = '\n'.code.toByte()
    }
}
