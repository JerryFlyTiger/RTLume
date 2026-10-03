package dev.rtlume.lsp.encoding

import junit.framework.TestCase

class LspColumnsTest : TestCase() {
    private val emoLine = "  /* 😀😀 */ wire w_emo = undef_emoji_cmt;"
    private val cjkLine = "  initial \$display(\"溫度 %d\", undef_cjk_str);"

    fun testAscii() {
        assertEquals(5, LspColumns.utf16ToUtf8Col("abcdefgh", 5))
        assertEquals(5, LspColumns.utf8ToUtf16Col("abcdefgh", 5))
    }

    fun testGoldenEmoji() {
        val name = "undef_emoji_cmt"
        val u16 = emoLine.indexOf(name)
        assertEquals(26, u16)
        assertEquals(24, emoLine.codePointCount(0, u16))
        assertEquals(30, LspColumns.utf16ToUtf8Col(emoLine, 26))
        assertEquals(26, LspColumns.utf8ToUtf16Col(emoLine, 30))
    }

    fun testGoldenCjk() {
        val u16 = cjkLine.indexOf("undef_cjk_str")
        assertEquals(28, u16)
        assertEquals(32, LspColumns.utf16ToUtf8Col(cjkLine, 28))
        assertEquals(28, LspColumns.utf8ToUtf16Col(cjkLine, 32))
    }

    fun testCjkThreeBytesOneUnit() {
        assertEquals(3, LspColumns.utf16ToUtf8Col("溫度", 1))
        assertEquals(1, LspColumns.utf8ToUtf16Col("溫度", 3))
    }

    fun testTwoByteCharsGolden() {
        val line = "µ°éΩab" // each of the first four is 1 UTF-16 unit and 2 UTF-8 bytes
        assertEquals(8, LspColumns.utf16ToUtf8Col(line, 4))
        assertEquals(4, LspColumns.utf16ToUtf8Col(line, 2))
        assertEquals(4, LspColumns.utf8ToUtf16Col(line, 8))
        assertEquals(2, LspColumns.utf8ToUtf16Col(line, 4))
        assertEquals(1, LspColumns.utf8ToUtf16Col(line, 3)) // inside the 2-byte char rounds down
        assertEquals(10, LspColumns.utf16ToUtf8Col(line, 6))
        assertEquals(6, LspColumns.utf8ToUtf16Col(line, 10))
    }

    fun testByteInsideCharacterRoundsDown() {
        assertEquals(1, LspColumns.utf8ToUtf16Col("a溫b", 2)) // inside the 3-byte char
        assertEquals(1, LspColumns.utf8ToUtf16Col("a溫b", 3))
        assertEquals(1, LspColumns.utf8ToUtf16Col("a😀b", 3)) // inside the 4-byte emoji
        assertEquals(3, LspColumns.utf8ToUtf16Col("a😀b", 5))
    }

    fun testUtf16InsideSurrogatePairRoundsDown() {
        assertEquals(1, LspColumns.utf16ToUtf8Col("a😀b", 2))
        assertEquals(5, LspColumns.utf16ToUtf8Col("a😀b", 3))
    }

    fun testPastEndClamps() {
        assertEquals(3, LspColumns.utf16ToUtf8Col("abc", 99))
        assertEquals(3, LspColumns.utf8ToUtf16Col("abc", 99))
        assertEquals(3, LspColumns.utf16ToUtf8Col("溫", 99))
        assertEquals(1, LspColumns.utf8ToUtf16Col("溫", 99))
    }

    fun testLineBreaksLikeSlang() {
        val d = LspDocumentText("a\r\nb\rc\nd\n\re\n\nf")
        assertEquals(listOf("a", "b", "c", "d", "e", "", "f"), (0 until d.lineCount).map { d.lineAt(it) })
        assertNull(d.lineAt(7))
        val t = LspDocumentText("x\n")
        assertEquals(2, t.lineCount)
        assertEquals("", t.lineAt(1))
    }

    fun testUtf8SizeBoundaries() {
        // (char, UTF-8 byte length) at each encoding-length boundary. The leading '\u00E9' (2 bytes) keeps
        // every line off the all-ASCII fast path, so U+007F is really sized.
        for ((c, size) in listOf('\u007F' to 1, '\u0080' to 2, '\u07FF' to 2, '\u0800' to 3)) {
            val line = "\u00E9${c}b"
            assertEquals("U+%04X".format(c.code), 2 + size, LspColumns.utf16ToUtf8Col(line, 2))
            assertEquals("U+%04X".format(c.code), 2, LspColumns.utf8ToUtf16Col(line, 2 + size))
            assertEquals("U+%04X".format(c.code), 3 + size, LspColumns.utf16ToUtf8Col(line, 3))
        }
        // The prefix above hides the fast-path threshold, so check it directly.
        assertTrue(LspColumns.isAscii("a\u007Fb"))
        assertFalse(LspColumns.isAscii("a\u0080b"))
    }
}
