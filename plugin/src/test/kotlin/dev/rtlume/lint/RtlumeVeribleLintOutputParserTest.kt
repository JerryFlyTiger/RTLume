package dev.rtlume.lint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain-JUnit tests for [RtlumeVeribleLintOutputParser] (PLAN.md §4 M3c spec
 * 3's "純函式單元測試"): no verible process, no PSI fixture needed. See
 * [RtlumeRealVeribleLintTest] for the real-process scenarios.
 */
class RtlumeVeribleLintOutputParserTest {

    @Test
    fun `violation with colEnd is parsed from stderr`() {
        val violations = RtlumeVeribleLintOutputParser.parse(
            stdout = "",
            stderr = "foo.sv:1:8-10: Declared module does not match the first dot-delimited component of file name: \"foo\" [Style: file-names] [module-filename]\n",
        )
        assertEquals(1, violations.size)
        val v = violations[0]
        assertEquals(1, v.line)
        assertEquals(8, v.col)
        assertEquals(10, v.colEnd)
        assertEquals("module-filename", v.rule)
        assertEquals(
            "Declared module does not match the first dot-delimited component of file name: \"foo\"",
            v.message,
        )
    }

    @Test
    fun `violation without colEnd has null colEnd`() {
        val violations = RtlumeVeribleLintOutputParser.parse(
            stdout = "",
            stderr = "-:3:5: some single-column violation [Style: cat] [some-rule]\n",
        )
        assertEquals(1, violations.size)
        assertEquals(5, violations[0].col)
        assertEquals(null, violations[0].colEnd)
        assertEquals("some-rule", violations[0].rule)
    }

    @Test
    fun `violations are read from both stdout and stderr`() {
        val violations = RtlumeVeribleLintOutputParser.parse(
            stdout = "-:1:1: from stdout [Style: a] [rule-a]\n",
            stderr = "-:2:1: from stderr [Style: b] [rule-b]\n",
        )
        assertEquals(2, violations.size)
        assertTrue(violations.any { it.rule == "rule-a" })
        assertTrue(violations.any { it.rule == "rule-b" })
    }

    /** A syntax error line (no `[Style: ...] [rule]` suffix) must not become a violation. */
    @Test
    fun `line without rule suffix is dropped`() {
        val violations = RtlumeVeribleLintOutputParser.parse(
            stdout = "-:2:12: syntax error at token \";\"\n",
            stderr = "",
        )
        assertEquals(emptyList<RtlumeLintViolation>(), violations)
    }

    @Test
    fun `garbage line is dropped`() {
        val violations = RtlumeVeribleLintOutputParser.parse(
            stdout = "not a verible output line at all\n",
            stderr = "",
        )
        assertEquals(emptyList<RtlumeLintViolation>(), violations)
    }

    @Test
    fun `blank lines are dropped`() {
        val violations = RtlumeVeribleLintOutputParser.parse(stdout = "\n\n", stderr = "\n")
        assertEquals(emptyList<RtlumeLintViolation>(), violations)
    }
}
