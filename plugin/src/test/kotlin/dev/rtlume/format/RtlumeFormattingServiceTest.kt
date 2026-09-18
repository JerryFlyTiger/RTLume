package dev.rtlume.format

import com.intellij.openapi.util.TextRange
import dev.rtlume.RtlumePlatformTestCase

/**
 * Pure-function/light-fixture coverage for [RtlumeFormattingService] that
 * doesn't need a real verible-verilog-format process - see
 * [dev.rtlume.format.RtlumeRealVeribleFormatTest] for the real-process
 * scenarios (PLAN.md §4 M3b spec 5).
 */
class RtlumeFormattingServiceTest : RtlumePlatformTestCase() {

    fun testCanFormatAcceptsAllFourRtlumeExtensions() {
        val service = RtlumeFormattingService()
        for (name in listOf("a.sv", "a.svh", "a.v", "a.vh")) {
            val psiFile = myFixture.addFileToProject(name, "module m; endmodule\n")
            assertTrue(name, service.canFormat(psiFile))
        }
    }

    fun testCanFormatRejectsNonRtlumeFile() {
        val service = RtlumeFormattingService()
        val psiFile = myFixture.addFileToProject("notes.txt", "hi")
        assertFalse(service.canFormat(psiFile))
    }

    /** PLAN.md §4 M3b spec 3: "整份檔案請求不帶 --lines" is decided by the caller, not this function. */
    fun testToLinesArgumentSingleRange() {
        val text = "line1\nline2\nline3\n"
        val arg = RtlumeFormattingService.toLinesArgument(text, listOf(TextRange(6, 11)))
        assertEquals("--lines=2-2", arg)
    }

    fun testToLinesArgumentMultipleRanges() {
        val text = "line1\nline2\nline3\nline4\n"
        val arg = RtlumeFormattingService.toLinesArgument(text, listOf(TextRange(0, 5), TextRange(18, 23)))
        assertEquals("--lines=1-1,4-4", arg)
    }

    fun testToLinesArgumentEmptyRangeStillYieldsOneLine() {
        val text = "line1\nline2\n"
        // An empty (caret) range at the very start of line2.
        val arg = RtlumeFormattingService.toLinesArgument(text, listOf(TextRange(6, 6)))
        assertEquals("--lines=2-2", arg)
    }

    /**
     * PLAN.md §4 M3b 第 1 輪冷讀 item 1: `endOffset` right at the *start* of
     * the next line (i.e. right after the newline that ends the range's own
     * last line) must not count that next line as included. Without the
     * `-1`/`maxOf` adjustment, `lineOf(range.endOffset)` for offset 11 below
     * (the very first character of "line3") would return line 3 instead of 2
     * - every other test's ranges end strictly inside their last line, so
     * they can't tell the two apart.
     */
    fun testToLinesArgumentEndOffsetAtStartOfNextLineExcludesThatLine() {
        val text = "line1\nline2\nline3\n"
        // "line1\n" = offsets 0-5, "line2\n" = 6-11, "line3\n" = 12-17.
        // Range covers all of line2 including its trailing newline (offset 11),
        // landing endOffset exactly on the first character of line3 (offset 12).
        val arg = RtlumeFormattingService.toLinesArgument(text, listOf(TextRange(6, 12)))
        assertEquals("--lines=2-2", arg)
    }

    /** PLAN.md §4 M3b 第 1 輪冷讀 item 8: ranges must be sorted before joining, not taken as given. */
    fun testToLinesArgumentSortsOutOfOrderRanges() {
        val text = "line1\nline2\nline3\nline4\n"
        val arg = RtlumeFormattingService.toLinesArgument(text, listOf(TextRange(18, 23), TextRange(0, 5)))
        assertEquals("--lines=1-1,4-4", arg)
    }

    /** Matches the real `-: <stdin_name>:<line>:<col>: <message>` shape verible prints on stderr. */
    fun testParseErrorOffsetFindsLineColAndConvertsToOffset() {
        val text = "module foo\n"
        val offset = RtlumeFormattingService.parseErrorOffset("-: foo.sv:2:1: syntax error (unexpected EOF)", text)
        assertEquals(11, offset)
    }

    fun testParseErrorOffsetReturnsNullWhenNoLineColFound() {
        assertNull(RtlumeFormattingService.parseErrorOffset("some unrelated message with no position", "abc"))
    }
}
