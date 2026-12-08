package dev.rtlume.lsp.encoding

import dev.rtlume.lsp.SlangWcpSentinel
import java.io.ByteArrayInputStream
import java.io.InputStream
import junit.framework.TestCase

class StderrRepeatCollapserTest : TestCase() {

    /** Hands out at most [step] bytes per read, so lines get split across reads. */
    private class Trickle(data: ByteArray, private val step: Int) : InputStream() {
        private val inner = ByteArrayInputStream(data)
        override fun read(): Int = inner.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, minOf(len, step))
        override fun available(): Int = inner.available()
    }

    /** Serves `data` as is (`available()` is what is left) and counts the bulk `read` calls in [reads]. */
    private class Scripted(data: ByteArray) : InputStream() {
        private val inner = ByteArrayInputStream(data)
        var reads = 0
        override fun read(): Int = inner.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            reads++
            return inner.read(b, off, len)
        }
        override fun available(): Int = inner.available()
    }

    private fun collapse(input: String, limit: Int = 1_000_000, step: Int = 8192, maxLine: Int = 64 * 1024): String =
        String(StderrRepeatCollapser(Trickle(input.toByteArray(Charsets.UTF_8), step), limit, maxLine).readBytes(), Charsets.UTF_8)

    private fun marker(n: Int) = "[RTLume] previous line repeated $n more times\n"

    fun testK1DistinctLinesPassThrough() = assertEquals("a\nb\nc\n", collapse("a\nb\nc\n"))

    fun testK2ConsecutiveRepeatsFold() =
        assertEquals("a\n" + marker(4) + "b\n", collapse("a\n".repeat(5) + "b\n"))

    fun testK3EofFlushesCount() = assertEquals("a\n" + marker(2), collapse("a\n".repeat(3)))

    fun testK4NonConsecutiveRepeatsKept() = assertEquals("a\nb\na\n", collapse("a\nb\na\n"))

    fun testK5OneByteAtATime() =
        assertEquals("a\n" + marker(4) + "b\n", collapse("a\n".repeat(5) + "b\n", step = 1))

    fun testK6CrLf() {
        assertEquals("a\r\n" + marker(2), collapse("a\r\n".repeat(3)))
        assertEquals("a\r\na\n", collapse("a\r\na\n"))
    }

    fun testK7PartialLineAtEof() = assertEquals("a\n" + marker(1) + "xyz", collapse("a\na\nxyz"))

    fun testK8MidwayCount() =
        assertEquals("a\n" + marker(3) + marker(3) + marker(1), collapse("a\n".repeat(8), limit = 3))

    fun testK9OverlongLineWithoutNewline() {
        val big = "x".repeat(64 * 1024 * 2 + 17)
        assertEquals(big, collapse(big))
        assertEquals(big, collapse(big, step = 1000))
        // small injected limit; the partial pieces do not take part in repeat comparison
        val small = "abcabcabcabc"
        assertEquals(small, collapse(small, maxLine = 4))
        assertEquals(small + "\n", collapse(small + "\n", maxLine = 4))
    }

    fun testK10Available() {
        val full = Scripted("hello\n".toByteArray())
        val c = StderrRepeatCollapser(full)
        assertTrue(c.available() > 0)
        val buf = ByteArray(100)
        val reads = full.reads
        assertEquals(6, c.read(buf))
        assertEquals(reads, full.reads) // served from the buffer, no further blocking read
        assertEquals("hello\n", String(buf, 0, 6))

        val half = Scripted("hel".toByteArray())
        assertEquals(0, StderrRepeatCollapser(half).available())
    }

    fun testK11SentinelCompat() {
        val flood = "INFO: Server started with pid: 1\n" +
            "WCP select() failure: Bad file descriptor\n".repeat(1000) +
            "WCP send failed: Bad file descriptor\n"
        val out = collapse(flood, step = 100)
        assertTrue("output ${out.length} bytes", out.length < 300)
        val s = SlangWcpSentinel()
        for (i in out.indices step 7) s.feed(out.substring(i, minOf(out.length, i + 7)))
        assertEquals(SlangWcpSentinel.State.DEAD, s.state)

        val s2 = SlangWcpSentinel()
        val out2 = collapse(flood + "INFO: Server started with pid: 2\n")
        s2.feed(out2)
        assertEquals(SlangWcpSentinel.State.FRESH, s2.state)
    }

    private fun collapserOf(input: String, maxLine: Int = 64 * 1024) =
        StderrRepeatCollapser(ByteArrayInputStream(input.toByteArray(Charsets.UTF_8)), 1_000_000, maxLine)

    fun testK12TailOfOverlongLineDoesNotSeedComparison() {
        val input = "ab\n" + "xxxxxab\n" + "ab\n"
        assertEquals(input, collapse(input, maxLine = 4))
    }

    fun testK21OverlongTailThenRepeatsAfterIt() =
        assertEquals(
            "xxxxxab\n" + "a\n" + marker(2) + "b\n",
            collapse("xxxxxab\n" + "a\n".repeat(3) + "b\n", maxLine = 4),
        )

    fun testK22OneByteStepVariants() {
        val k12 = "ab\n" + "xxxxxab\n" + "ab\n"
        assertEquals(k12, collapse(k12, maxLine = 4, step = 1))
        assertEquals(
            "xxxxxab\n" + "a\n" + marker(2) + "b\n",
            collapse("xxxxxab\n" + "a\n".repeat(3) + "b\n", maxLine = 4, step = 1),
        )
    }

    fun testK23ReadArgumentChecks() {
        val c = collapserOf("hello\n")
        val b = ByteArray(3)
        for ((o, l) in listOf(2 to 2, -1 to 1, 0 to -1)) {
            try {
                c.read(b, o, l)
                fail("expected IndexOutOfBoundsException for off=$o len=$l")
            } catch (_: IndexOutOfBoundsException) {
            }
        }
        // on an exhausted source only the up-front check can reject these (otherwise: -1, or 0 for len == 0)
        for ((o, l) in listOf(0 to -1, 5 to 0)) {
            try {
                StderrRepeatCollapser(ByteArrayInputStream(ByteArray(0))).read(ByteArray(4), o, l)
                fail("expected IndexOutOfBoundsException on empty source for off=$o len=$l")
            } catch (_: IndexOutOfBoundsException) {
            }
        }
        assertEquals(0, StderrRepeatCollapser(ByteArrayInputStream(ByteArray(0))).read(ByteArray(4), 0, 0))
    }

    fun testK24ReadHonoursOffset() {
        val c = collapserOf("hello\n")
        val b = ByteArray(10) { 0x55 }
        assertEquals(3, c.read(b, 2, 3))
        assertEquals(0x55.toByte(), b[0])
        assertEquals(0x55.toByte(), b[1])
        assertEquals("hel", String(b, 2, 3, Charsets.UTF_8))
        for (i in 5 until 10) assertEquals(0x55.toByte(), b[i])
    }

    fun testK13FlushBeforeOverlongPiece() =
        assertEquals("a\n" + marker(1) + "xxxxxxx", collapse("a\na\nxxxxxxx", maxLine = 4))

    fun testK14OverlongBoundary() {
        assertEquals("abcd\n" + marker(1), collapse("abcd\nabcd\n", maxLine = 4))
        assertEquals("abcde\nabcde\n", collapse("abcde\nabcde\n", maxLine = 4))
    }

    fun testK15BulkReadHonoursLen() {
        val c = collapserOf("hello\nhello\nworld\n")
        val b = ByteArray(3)
        val acc = java.io.ByteArrayOutputStream()
        while (true) {
            val n = c.read(b, 0, 3)
            if (n < 0) break
            assertTrue("n=$n", n in 1..3)
            acc.write(b, 0, n)
        }
        assertEquals("hello\n" + marker(1) + "world\n", String(acc.toByteArray(), Charsets.UTF_8))
    }

    fun testK16SingleByteReadIsUnsigned() {
        val c = StderrRepeatCollapser(ByteArrayInputStream(byteArrayOf(0xFF.toByte(), 0x80.toByte(), '\n'.code.toByte())))
        assertEquals(255, c.read())
        assertEquals(128, c.read())
        assertEquals(10, c.read())
        assertEquals(-1, c.read())
    }

    fun testK17CloseClosesSource() {
        var closed = false
        val src = object : ByteArrayInputStream(ByteArray(0)) {
            override fun close() {
                closed = true
            }
        }
        StderrRepeatCollapser(src).close()
        assertTrue(closed)
    }

    fun testK18MarkerLineIsInertForSentinel() {
        val markerLine = collapse("x\nx\n").removePrefix("x\n")
        assertEquals(marker(1), markerLine)
        val fresh = SlangWcpSentinel()
        fresh.feed(markerLine)
        assertEquals(SlangWcpSentinel.State.FRESH, fresh.state)

        val linked = SlangWcpSentinel()
        linked.feed("WCP connection established\n")
        assertEquals(SlangWcpSentinel.State.LINKED, linked.state)
        linked.feed(markerLine)
        assertEquals(SlangWcpSentinel.State.LINKED, linked.state)

        val awaiting = SlangWcpSentinel()
        assertTrue(awaiting.tryMarkSent())
        assertEquals(SlangWcpSentinel.State.AWAITING, awaiting.state)
        awaiting.feed(markerLine)
        assertEquals(SlangWcpSentinel.State.AWAITING, awaiting.state)
    }

    fun testK19FirstCopyAloneCarriesDead() {
        val flood = "WCP connection established\n" + "WCP select() failure: Bad file descriptor\n".repeat(1000)
        val out = collapse(flood, step = 100)
        assertTrue("output ${out.length} bytes", out.length < 300)
        val s = SlangWcpSentinel()
        s.feed(out)
        assertEquals(SlangWcpSentinel.State.DEAD, s.state)
    }

    fun testK20StreamedFlood() {
        val line = "WCP select() failure: Bad file descriptor\n".toByteArray()
        val total = 800_000
        val t0 = System.nanoTime()
        // The collapser swallows the whole flood inside one read() call, so the time limit is also checked in the source.
        fun checkTime(what: String) {
            val elapsed = (System.nanoTime() - t0) / 1_000_000
            if (elapsed > 30_000) fail("K20 over 30 s ($what): ${elapsed}ms")
        }
        val gen = object : InputStream() {
            var sent = 0
            var off = 0
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off0: Int, len: Int): Int {
                if (sent >= total) return -1
                checkTime("source served $sent of $total lines")
                var n = 0
                while (n < len && sent < total) {
                    b[off0 + n++] = line[off++]
                    if (off == line.size) {
                        off = 0
                        sent++
                    }
                }
                return n
            }
            override fun available(): Int = 0
        }
        val c = StderrRepeatCollapser(gen)
        val buf = ByteArray(8192)
        var outBytes = 0L
        while (true) {
            val n = c.read(buf, 0, buf.size)
            if (n < 0) break
            outBytes += n
            checkTime("read $outBytes bytes")
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("K20 elapsed ${ms}ms outBytes=$outBytes")
        assertTrue("output $outBytes bytes", outBytes < 300)
    }
}
