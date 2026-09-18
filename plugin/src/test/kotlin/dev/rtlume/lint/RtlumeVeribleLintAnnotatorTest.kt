package dev.rtlume.lint

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Plain-JUnit test for [RtlumeVeribleLintAnnotator.codepointIndexToUtf16Offset]
 * (PLAN.md §4 M3c 第 1 輪冷讀 item 2's "純函式測試"): no verible process, no PSI
 * fixture needed. See [RtlumeRealVeribleLintTest] for the real-process,
 * real-`Document` emoji scenario this pure conversion feeds into.
 */
class RtlumeVeribleLintAnnotatorTest {

    @Test
    fun `codepoint index before any non-BMP character equals the UTF-16 offset`() {
        val line = "wire a;"
        assertEquals(0, RtlumeVeribleLintAnnotator.codepointIndexToUtf16Offset(line, 0))
        assertEquals(5, RtlumeVeribleLintAnnotator.codepointIndexToUtf16Offset(line, 5))
        assertEquals(line.length, RtlumeVeribleLintAnnotator.codepointIndexToUtf16Offset(line, line.length))
    }

    /**
     * "🎉" is a single Unicode codepoint (U+1F389) but 2 UTF-16 code units
     * (a surrogate pair) - a codepoint index past it must add 1 extra UTF-16
     * unit per such character (M3c 第 1 輪冷讀 item 2's "117 vs UTF-16 118"
     * finding).
     */
    @Test
    fun `codepoint index after a non-BMP character is offset by the surrogate pair`() {
        val line = "// 🎉 wire a;"
        // Codepoints: '/','/',' ','🎉',' ','w',... - index 3 is the emoji
        // codepoint itself (UTF-16 offset 3, unaffected yet); index 4 (just
        // past it) is UTF-16 offset 5 (3 + 2 surrogate code units), not 4.
        assertEquals(3, RtlumeVeribleLintAnnotator.codepointIndexToUtf16Offset(line, 3))
        assertEquals(5, RtlumeVeribleLintAnnotator.codepointIndexToUtf16Offset(line, 4))
        assertEquals(6, RtlumeVeribleLintAnnotator.codepointIndexToUtf16Offset(line, 5))
    }

    /** A codepoint index past the end of the line clamps to the line's UTF-16 length instead of throwing. */
    @Test
    fun `codepoint index past the end of the line is clamped`() {
        val line = "wire a;"
        assertEquals(line.length, RtlumeVeribleLintAnnotator.codepointIndexToUtf16Offset(line, 1000))
    }
}
