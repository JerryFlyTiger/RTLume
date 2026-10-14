package dev.rtlume.lint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain-JUnit tests for [RtlumeVerilatorOutputParser] (PLAN.md M11-B). The
 * text files under the `verilator` test resources directory are real stderr recorded from verilator 5.052
 * (`--lint-only -Wall -Wno-fatal -Wno-DECLFILENAME -Wno-MULTITOP --timing`,
 * absolute paths rewritten to `/proj`), so they do not depend on the verilator
 * version of the CI runner.
 */
class RtlumeVerilatorOutputParserTest {

    private fun resource(name: String): String =
        javaClass.getResourceAsStream("/verilator/$name.txt")!!.use { it.readBytes().toString(Charsets.UTF_8) }

    // --- parse: recorded output -------------------------------------------------

    @Test
    fun `warnings and a coded error with path containing spaces and chinese`() {
        val msgs = RtlumeVerilatorOutputParser.parse(resource("modmissing-and-widthtrunc"))
        assertEquals(6, msgs.size)

        val first = msgs[0]
        assertFalse(first.isError)
        assertEquals("WIDTHTRUNC", first.code)
        assertEquals("/proj/設計 空白/b.sv", first.path)
        assertEquals(3, first.line)
        assertEquals(12, first.column)
        assertEquals(1, first.markerLength)
        assertEquals(
            "Operator ASSIGNW expects 4 bits on the Assign RHS, but Assign RHS's VARREF 'x' generates 8 bits.",
            first.text,
        )

        val missing = msgs[1]
        assertTrue(missing.isError)
        assertEquals("MODMISSING", missing.code)
        assertEquals("/proj/設計 空白/b.sv", missing.path)
        assertEquals(6, missing.line)
        assertEquals(3, missing.column)
        assertEquals(5, missing.markerLength)
        assertEquals("Cannot find file containing module: 'nomod'", missing.text)

        // second WIDTHTRUNC: same code, no URL / lint_off lines follow it
        assertEquals("WIDTHTRUNC", msgs[2].code)
        assertEquals(8, msgs[2].line)
        assertEquals(12, msgs[2].column)

        assertEquals("/proj/設計 空白/a.sv", msgs[3].path)
        assertEquals(4, msgs[3].line)
        assertEquals(14, msgs[3].column)
        assertEquals(10, msgs[4].line)
        assertEquals(27, msgs[4].column)

        val exiting = msgs[5]
        assertTrue(exiting.isError)
        assertNull(exiting.code)
        assertNull(exiting.path)
        assertNull(exiting.line)
        assertNull(exiting.column)
        assertNull(exiting.markerLength)
        assertEquals("Exiting due to 1 error(s)", exiting.text)
    }

    @Test
    fun `note, url, lint_off and Looked in lines never leak into text or become messages`() {
        val msgs = RtlumeVerilatorOutputParser.parse(resource("modmissing-and-widthtrunc"))
        for (m in msgs) {
            assertFalse(m.text, m.text.contains("note:"))
            assertFalse(m.text, m.text.contains("verilator.org"))
            assertFalse(m.text, m.text.contains("lint_off"))
        }
        assertEquals(listOf(false, true, false, false, false, true), msgs.map { it.isError })
    }

    @Test
    fun `recorded multi-warning output with a chinese source line`() {
        val msgs = RtlumeVerilatorOutputParser.parse(resource("d-chinese-line"))
        assertEquals(3, msgs.size)
        assertEquals(listOf("WIDTHTRUNC", "BLKSEQ", "UNUSEDSIGNAL"), msgs.map { it.code })
        assertEquals("Bits of signal are not used: 'x'[7:4]", msgs[2].text)
        assertEquals(1, msgs[2].line)
        assertEquals(45, msgs[2].column)
        assertEquals("Blocking assignment '=' in sequential logic process", msgs[1].text)
    }

    @Test
    fun `report banner after the messages is ignored`() {
        // the banner goes to stdout in real runs; kept as inline text, not in the fixtures
        val text = "%Warning-X: /p/a.sv:1:2: primary\n  1 | abc\n" +
            "- V e r i l a t i o n   R e p o r t: Verilator 5.052\n" +
            "    |  ^~~~~~\n" +
            "- Verilator: Walltime 0.022 s\n"
        val m = RtlumeVerilatorOutputParser.parse(text).single()
        assertNull(m.markerLength)
        assertEquals("primary", m.text)
    }

    @Test
    fun `five digit line number source line is kept and its marker used`() {
        val m = RtlumeVerilatorOutputParser.parse(
            "%Warning-X: /p/a.sv:10000:2: primary\n10000 |   abc\n      |  ^~~\n",
        ).single()
        assertEquals(3, m.markerLength)
        assertEquals("  abc", m.sourceLine)
    }

    @Test
    fun `six digit line number source line is kept and its marker used`() {
        val m = RtlumeVerilatorOutputParser.parse(
            "%Warning-X: /p/a.sv:100000:2: primary\n100000 |   abc\n       |  ^~~\n",
        ).single()
        assertEquals(3, m.markerLength)
        assertEquals("  abc", m.sourceLine)
    }

    @Test
    fun `marker line after an unindented line is not merged into the previous message`() {
        val text = "%Warning-X: /p/a.sv:1:2: primary\nunindented noise\n  1 | abc\n    |  ^~~\n"
        val m = RtlumeVerilatorOutputParser.parse(text).single()
        assertNull(m.markerLength)
        assertNull(m.sourceLine)
    }

    @Test
    fun `secondary location line is not a diagnostic and its marker is not used`() {
        val msgs = RtlumeVerilatorOutputParser.parse(resource("multidriven"))
        assertEquals(1, msgs.size)
        val m = msgs[0]
        assertEquals("MULTIDRIVEN", m.code)
        assertEquals("/proj/設計 空白/m.sv", m.path)
        assertEquals(1, m.line)
        assertEquals(55, m.column)
        assertEquals("Signal has multiple driving blocks with different clocking: 'y'", m.text)
        // the only `^` in this output belongs to a secondary location
        assertNull(m.markerLength)
    }

    @Test
    fun `syntax error has no code but a location`() {
        val msgs = RtlumeVerilatorOutputParser.parse(resource("syntax-error"))
        assertEquals(2, msgs.size)
        val e = msgs[0]
        assertTrue(e.isError)
        assertNull(e.code)
        assertEquals("/proj/設計 空白/中文/c.sv", e.path)
        assertEquals(2, e.line)
        assertEquals(17, e.column)
        assertEquals(1, e.markerLength)
        assertEquals("syntax error, unexpected ';', expecting IDENTIFIER-for-type", e.text)
        assertNull(msgs[1].path)
        assertEquals("Exiting due to 1 error(s)", msgs[1].text)
    }

    @Test
    fun `file not found error has no location despite the colon in the text`() {
        val msgs = RtlumeVerilatorOutputParser.parse(resource("file-not-found"))
        assertEquals(2, msgs.size)
        val e = msgs[0]
        assertTrue(e.isError)
        assertNull(e.code)
        assertNull(e.path)
        assertNull(e.line)
        assertEquals("Cannot find file containing module: '/proj/nonexist.sv'", e.text)
        assertEquals("Exiting due to 1 error(s)", msgs[1].text)
    }

    @Test
    fun `invalid option is a single location-less error`() {
        val msgs = RtlumeVerilatorOutputParser.parse(resource("invalid-option"))
        assertEquals(1, msgs.size)
        assertTrue(msgs[0].isError)
        assertNull(msgs[0].path)
        assertEquals("Invalid option: --bogus-opt", msgs[0].text)
    }

    @Test
    fun `comment offset output is parsed as reported`() {
        val msgs = RtlumeVerilatorOutputParser.parse(resource("a-comment-offset"))
        assertEquals(7, msgs.size)
        assertEquals(listOf(4, 10, 6, 1, 3, 10, 10), msgs.map { it.line })
        assertEquals(listOf(14, 27, 7, 45, 15, 15, 42), msgs.map { it.column })
    }

    // --- parse: synthetic edge cases --------------------------------------------

    @Test
    fun `marker length comes from the primary location when a marker precedes the secondary`() {
        val text = """
            %Warning-X: /p/a.sv:1:2: primary
                 1 | abc
                   |  ^~~
                              /p/a.sv:2:2: ... Location of other
                 2 | abcdefgh
                   |  ^~~~~~
                              ... For warning description see https://verilator.org/warn/X?v=5.052
        """.trimIndent()
        val m = RtlumeVerilatorOutputParser.parse(text).single()
        assertEquals(3, m.markerLength)
    }

    @Test
    fun `only the first marker line is used`() {
        val text = "%Warning-X: /p/a.sv:1:2: primary\n  1 | abc\n    |  ^~\n    |  ^~~~~\n"
        assertEquals(2, RtlumeVerilatorOutputParser.parse(text).single().markerLength)
    }

    @Test
    fun `garbage and empty input do not throw`() {
        assertEquals(emptyList<RtlumeVerilatorMessage>(), RtlumeVerilatorOutputParser.parse(""))
        assertEquals(emptyList<RtlumeVerilatorMessage>(), RtlumeVerilatorOutputParser.parse("hello\n  world\n|^~~\n"))
        val msgs = RtlumeVerilatorOutputParser.parse("%Warning-: x\n%Warn: y\n%Warning-A:no space\n%Warning-B: /p/a.sv:99999999999:1: big\n")
        // a line number that overflows Int degrades to a location-less message instead of throwing
        assertEquals(1, msgs.size)
        assertEquals("B", msgs[0].code)
        assertNull(msgs[0].line)
    }

    @Test
    fun `crlf line endings are tolerated`() {
        val m = RtlumeVerilatorOutputParser.parse("%Warning-X: /p/a.sv:3:4: hello\r\n  3 | abc\r\n    |    ^~~\r\n").single()
        assertEquals("hello", m.text)
        assertEquals(3, m.markerLength)
    }

    @Test
    fun `long indented non-diagnostic line parses quickly`() {
        val text = "%Warning-X: /p/a.sv:1:2: primary\n" + " ".repeat(50_000) + "no location here\n    |  ^~\n"
        val start = System.nanoTime()
        val m = RtlumeVerilatorOutputParser.parse(text).single()
        val ms = (System.nanoTime() - start) / 1_000_000
        assertEquals(2, m.markerLength)
        assertTrue("took ${ms}ms", ms < 1000)
    }

    @Test
    fun `time-like text in a source display line is not a secondary location`() {
        val text = "%Warning-X: /p/a.sv:1:2: primary\n" +
            "    1 | // at 10:30:15: x\n" +
            "      |  ^~~~\n"
        val m = RtlumeVerilatorOutputParser.parse(text).single()
        assertEquals(4, m.markerLength)
    }

    @Test
    fun `location regex takes the first location when the header text contains another`() {
        val m = RtlumeVerilatorOutputParser.parse("%Warning-X: /p/x.sv:1:2: see x.sv:9:9: here\n").single()
        assertEquals("/p/x.sv", m.path)
        assertEquals(1, m.line)
        assertEquals(2, m.column)
        assertEquals("see x.sv:9:9: here", m.text)
    }

    @Test
    fun `source line is the text after the bar of the primary display line`() {
        val text = "%Warning-X: /p/a.sv:1:2: primary\n    1 | assign  x = y;\n      |  ^~~\n" +
            "      /p/a.sv:2:2: ... Location of other\n    2 | second\n      |  ^\n"
        val m = RtlumeVerilatorOutputParser.parse(text).single()
        assertEquals("assign  x = y;", m.sourceLine)
    }

    @Test
    fun `only the first source display line is kept`() {
        val text = "%Warning-X: /p/a.sv:1:2: primary\n    1 | first\n    2 | second\n      |  ^~~\n"
        assertEquals("first", RtlumeVerilatorOutputParser.parse(text).single().sourceLine)
    }

    @Test
    fun `source line is null when none is printed or it belongs to a secondary location`() {
        assertNull(RtlumeVerilatorOutputParser.parse("%Warning-X: /p/a.sv:1:2: primary\n").single().sourceLine)
        assertNull(RtlumeVerilatorOutputParser.parse(resource("multidriven")).single().sourceLine)
        assertEquals(
            "  assign z = (\"",
            RtlumeVerilatorOutputParser.parse(resource("d-chinese-line"))[0].sourceLine!!.take(15),
        )
    }

    // --- toLineSpan -------------------------------------------------------------

    private fun span(line: String, column: Int, markerLength: Int?) =
        RtlumeVerilatorOutputParser.toLineSpan(line, column, markerLength).let { it.start to it.endExclusive }

    @Test
    fun `ascii span uses column and marker length`() {
        assertEquals(4 to 7, span("abc def", 5, 3))
        assertEquals(0 to 1, span("abc def", 1, null))
        assertEquals(2 to 3, span("abc def", 3, 1))
    }

    @Test
    fun `null or non-positive marker length means one byte`() {
        assertEquals(1 to 2, span("abc", 2, null))
        assertEquals(1 to 2, span("abc", 2, 0))
    }

    @Test
    fun `byte column differs from char column after chinese`() {
        // a=0, 中=1..3, 文=4..6, b=7
        val line = "a中文b"
        assertEquals(3 to 4, span(line, 8, 1))
        assertEquals(1 to 2, span(line, 2, 3))
        assertEquals(1 to 3, span(line, 2, 6))
    }

    @Test
    fun `byte inside a multibyte char widens to the whole char`() {
        val line = "a中b"
        assertEquals(1 to 2, span(line, 3, 1)) // middle byte of 中
        assertEquals(1 to 2, span(line, 2, 1)) // first byte only
        assertEquals(1 to 3, span(line, 3, 3)) // mid-char start, ends at b
    }

    @Test
    fun `surrogate pair counts four bytes and two utf16 units`() {
        // x=0, U+1F600=1..4 (utf16 1..2), y=5 (utf16 3)
        val line = "x😀y"
        assertEquals(1 to 3, span(line, 2, 4))
        assertEquals(3 to 4, span(line, 6, 1))
        assertEquals(1 to 3, span(line, 4, 1)) // mid-emoji never splits the pair
    }

    @Test
    fun `end past the line end is cut and column past the line end marks the whole line`() {
        assertEquals(1 to 3, span("abc", 2, 10))
        assertEquals(0 to 3, span("abc", 4, 1)) // exactly one past the end
        assertEquals(0 to 3, span("abc", 99, 5))
    }

    @Test
    fun `empty line and bad columns do not throw`() {
        assertEquals(0 to 0, span("", 1, 1))
        assertEquals(0 to 0, span("", 50, null))
        assertEquals(0 to 1, span("abc", 0, 1))
        assertEquals(0 to 1, span("abc", -5, null))
    }

    @Test
    fun `column at or below zero with a long marker starts at the line start`() {
        assertEquals(0 to 3, span("abcdef", 0, 3))
        assertEquals(0 to 2, span("abcdef", -4, 2))
    }

    @Test
    fun `mixed ascii and two-byte char`() {
        val line = "a\u00e9b" // a=0, e-acute=1..2, b=3
        assertEquals(2 to 3, span(line, 4, 1))
        assertEquals(1 to 2, span(line, 2, 2))
    }

    @Test
    fun `one and two byte boundary at U+007F and U+0080`() {
        assertEquals(1 to 2, span("\u007fb", 2, 1)) // U+007F is 1 byte, so byte 2 is b
        assertEquals(0 to 1, span("\u0080b", 2, 1)) // U+0080 is 2 bytes, byte 2 is still inside it
        assertEquals(1 to 2, span("\u0080b", 3, 1))
    }

    @Test
    fun `two and three byte boundary at U+07FF and U+0800`() {
        assertEquals(1 to 2, span("\u07ffb", 3, 1))
        assertEquals(0 to 1, span("\u0800b", 3, 1))
        assertEquals(1 to 2, span("\u0800b", 4, 1))
    }

    @Test
    fun `three and four byte boundary at U+FFFF and U+10000`() {
        assertEquals(1 to 2, span("\uffffb", 4, 1)) // 3 bytes
        val four = "\ud800\udc00b" // U+10000, 4 bytes, 2 utf16 units
        assertEquals(0 to 2, span(four, 4, 1))
        assertEquals(2 to 3, span(four, 5, 1))
    }

    @Test
    fun `gbk charset counts two bytes per chinese char`() {
        val gbk = charset("GBK")
        val line = "a\u4e2d\u6587b" // a=0, 2 bytes each, b=5
        assertEquals(3 to 4, RtlumeVerilatorOutputParser.toLineSpan(line, 6, 1, gbk).let { it.start to it.endExclusive })
        assertEquals(1 to 3, RtlumeVerilatorOutputParser.toLineSpan(line, 2, 4, gbk).let { it.start to it.endExclusive })
        // the default (UTF-8) reads the same numbers differently
        assertEquals(2 to 3, span(line, 6, 1))
    }

    @Test
    fun `recorded chinese line column is converted from bytes`() {
        // d-chinese-line.txt: WIDTHTRUNC at 11:78. Four CJK chars add 8 bytes, so byte column 78 is
        // UTF-16 offset 69. Verilator's column is accurate inside Chinese strings (it only drifts after
        // a `/* */` comment or macro expansion), so offset 69 is the `=` of the final `assign w = x`.
        val line = "  assign z = (\"中文字串\" == \"ab\") ? x[0] : 1'b0; logic [3:0] w; assign w = x;"
        val s = RtlumeVerilatorOutputParser.toLineSpan(line, 78, 1)
        assertEquals(69 to 70, s.start to s.endExclusive)
        assertEquals('=', line[s.start])
        // reading the byte column as a char column would land at offset 77
        assertTrue(77 != s.start)
    }

    @Test
    fun `always_ff multidriven repeats the primary location with empty text and keeps source line and marker`() {
        val text = resource("multidriven-always-ff")
        // The test premise: line 3 is the empty-text repeat of the primary location; editors strip this trailing space.
        assertTrue("line 3 was: [${text.lines()[2]}]", text.lines()[2].endsWith(": "))
        val m = RtlumeVerilatorOutputParser.parse(text).single()
        assertEquals("MULTIDRIVEN", m.code)
        assertEquals("/proj/m.sv", m.path)
        assertEquals(3, m.line)
        assertEquals(28, m.column)
        assertEquals(1, m.markerLength)
        assertEquals("  always_ff @(posedge clk) y <= ~a;", m.sourceLine)
    }

    @Test
    fun `repeated location with empty text but another column is still secondary`() {
        val text = "%Warning-X: /p/a.sv:3:5: primary\n                      /p/a.sv:3:6: \n    3 | abc\n      |  ^~~\n"
        val m = RtlumeVerilatorOutputParser.parse(text).single()
        assertNull(m.sourceLine)
        assertNull(m.markerLength)
    }

    @Test
    fun `repeated location with another line or path is still secondary`() {
        for (loc in listOf("/p/a.sv:4:5: ", "/p/b.sv:3:5: ")) {
            val text = "%Warning-X: /p/a.sv:3:5: primary\n                      $loc\n    3 | abc\n      |  ^~~\n"
            val m = RtlumeVerilatorOutputParser.parse(text).single()
            assertNull(loc, m.sourceLine)
            assertNull(loc, m.markerLength)
        }
    }

    @Test
    fun `repeated location with non-empty text is still secondary`() {
        val text = "%Warning-X: /p/a.sv:3:5: primary\n                      /p/a.sv:3:5: ... Location of other\n    3 | abc\n      |  ^~~\n"
        val m = RtlumeVerilatorOutputParser.parse(text).single()
        assertNull(m.sourceLine)
        assertNull(m.markerLength)
    }
}
