package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase

/** Framing: `\0`-terminated UTF-8 JSON (survey-slang-wcp.md section 2). */
class WcpFrameDecoderTest : TestCase() {

    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8)

    fun testSingleMessage() {
        val d = WcpFrameDecoder()
        assertEquals(listOf("{\"a\":1}"), d.feed(bytes("{\"a\":1}\u0000")))
        assertFalse(d.isFailed)
    }

    fun testMultipleMessagesInOneChunkEmittedInOrder() {
        val d = WcpFrameDecoder()
        assertEquals(listOf("{\"a\":1}", "{\"b\":2}", "{\"c\":3}"), d.feed(bytes("{\"a\":1}\u0000{\"b\":2}\u0000{\"c\":3}\u0000")))
    }

    fun testMessageSplitAcrossChunksAccumulates() {
        val d = WcpFrameDecoder()
        assertEquals(emptyList<String>(), d.feed(bytes("{\"a\"")))
        assertEquals(emptyList<String>(), d.feed(bytes(":1")))
        assertEquals(listOf("{\"a\":1}"), d.feed(bytes("}\u0000")))
    }

    fun testCompleteThenPartialThenRest() {
        val d = WcpFrameDecoder()
        assertEquals(listOf("one"), d.feed(bytes("one\u0000tw")))
        assertEquals(listOf("two"), d.feed(bytes("o\u0000")))
    }

    fun testMultiByteUtf8SplitAcrossChunks() {
        val d = WcpFrameDecoder()
        val all = bytes("{\"s\":\"波形\"}\u0000")
        // split in the middle of the first 3-byte character
        val cut = all.indexOfFirst { it == 0xE6.toByte() } + 1
        assertEquals(emptyList<String>(), d.feed(all.copyOfRange(0, cut)))
        assertEquals(listOf("{\"s\":\"波形\"}"), d.feed(all.copyOfRange(cut, all.size)))
    }

    fun testFeedWithLengthIgnoresTrailingGarbage() {
        val d = WcpFrameDecoder()
        val buf = bytes("ab\u0000zzzz")
        assertEquals(listOf("ab"), d.feed(buf, 3))
        assertEquals(listOf("c"), d.feed(bytes("c\u0000")))
    }

    fun testExactlyAtLimitIsAccepted() {
        val d = WcpFrameDecoder(maxMessageBytes = 5)
        assertEquals(listOf("12345"), d.feed(bytes("12345\u0000")))
        assertFalse(d.isFailed)
    }

    fun testExactlyAtLimitWithoutTerminatorIsNotFailedThenEmitsOnNul() {
        val d = WcpFrameDecoder(maxMessageBytes = 5)
        assertEquals(emptyList<String>(), d.feed(bytes("12345")))
        assertFalse(d.isFailed)
        assertEquals(listOf("12345"), d.feed(bytes("\u0000")))
        assertFalse(d.isFailed)
    }

    fun testConsecutiveNulsEmitEmptyStrings() {
        val d = WcpFrameDecoder()
        assertEquals(listOf("", ""), d.feed(bytes("\u0000\u0000")))
        assertFalse(d.isFailed)
    }

    fun testOversizeCompleteMessageFails() {
        val d = WcpFrameDecoder(maxMessageBytes = 5)
        assertEquals(emptyList<String>(), d.feed(bytes("123456\u0000")))
        assertTrue(d.isFailed)
    }

    fun testOversizeAccumulatedAcrossChunksFails() {
        val d = WcpFrameDecoder(maxMessageBytes = 5)
        assertEquals(emptyList<String>(), d.feed(bytes("123")))
        assertFalse(d.isFailed)
        assertEquals(emptyList<String>(), d.feed(bytes("456")))
        assertTrue(d.isFailed)
    }

    fun testMessagesBeforeOversizeInSameChunkAreStillEmitted() {
        val d = WcpFrameDecoder(maxMessageBytes = 5)
        assertEquals(listOf("ok"), d.feed(bytes("ok\u0000toolong\u0000")))
        assertTrue(d.isFailed)
    }

    fun testFailedDecoderNeverEmitsAgain() {
        val d = WcpFrameDecoder(maxMessageBytes = 5)
        d.feed(bytes("toolong"))
        assertTrue(d.isFailed)
        assertEquals(emptyList<String>(), d.feed(bytes("ok\u0000")))
        assertTrue(d.isFailed)
    }

    fun testDefaultLimitIs16MB() {
        assertEquals(16 * 1024 * 1024, WcpFrameDecoder.DEFAULT_MAX_MESSAGE_BYTES)
    }

    fun testEncodeAppendsSingleNul() {
        val enc = WcpFrameDecoder.encode("{\"a\":1}")
        assertEquals(8, enc.size)
        assertEquals(0.toByte(), enc[7])
        assertEquals("{\"a\":1}", String(enc, 0, 7, Charsets.UTF_8))
    }

    fun testEncodeThenDecodeRoundTrip() {
        val d = WcpFrameDecoder()
        val msg = "{\"s\":\"波\"}"
        assertEquals(listOf(msg), d.feed(WcpFrameDecoder.encode(msg)))
    }
}
