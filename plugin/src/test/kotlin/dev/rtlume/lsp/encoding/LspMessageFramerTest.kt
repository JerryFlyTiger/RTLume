package dev.rtlume.lsp.encoding

import junit.framework.TestCase

class LspMessageFramerTest : TestCase() {
    private fun framed(s: String) = LspMessageFramer.frame(s.toByteArray(Charsets.UTF_8))

    fun testSingleMessageSplitInsideHeaderAndBody() {
        val bytes = framed("""{"a":1}""")
        val f = LspMessageFramer()
        val out = ArrayList<ByteArray>()
        // one byte at a time: splits fall inside "Content-Length", the CRLFCRLF, and the body
        for (b in bytes) out += f.feed(byteArrayOf(b))
        assertEquals(1, out.size)
        assertEquals("""{"a":1}""", String(out[0], Charsets.UTF_8))
    }

    fun testSplitExactlyInsideBlankLine() {
        val bytes = framed("""{"a":1}""")
        val cut = String(bytes, Charsets.ISO_8859_1).indexOf("\r\n\r\n") + 2
        val f = LspMessageFramer()
        assertTrue(f.feed(bytes, 0, cut).isEmpty())
        assertEquals(1, f.feed(bytes, cut, bytes.size - cut).size)
    }

    fun testSeveralMessagesInOneFeed() {
        val f = LspMessageFramer()
        val out = f.feed(framed("""{"a":1}""") + framed("""{"b":2}""") + framed("{}"))
        assertEquals(listOf("""{"a":1}""", """{"b":2}""", "{}"), out.map { String(it, Charsets.UTF_8) })
    }

    fun testContentLengthIsByteCount() {
        val body = """{"t":"溫度😀"}"""
        val bytes = framed(body)
        assertTrue(String(bytes, Charsets.ISO_8859_1).startsWith("Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n"))
        assertTrue(body.toByteArray(Charsets.UTF_8).size > body.length)
        val out = LspMessageFramer().feed(bytes + framed("{}"))
        assertEquals(body, String(out[0], Charsets.UTF_8))
        assertEquals(2, out.size)
    }

    fun testHeaderNameCaseInsensitiveAndExtraHeaders() {
        val body = "{}".toByteArray()
        val msg = ("content-length: 2\r\nContent-Type: application/vscode-jsonrpc; charset=utf-8\r\n\r\n").toByteArray() + body
        assertEquals(1, LspMessageFramer().feed(msg).size)
        val msg2 = ("Content-Type: x\r\nCONTENT-LENGTH:2\r\n\r\n").toByteArray() + body
        assertEquals(1, LspMessageFramer().feed(msg2).size)
    }

    fun testMissingContentLengthThrows() {
        try {
            LspMessageFramer().feed("Content-Type: x\r\n\r\n{}".toByteArray())
            fail("expected exception")
        } catch (_: LspFramingException) {
        }
    }
}
