package dev.rtlume.project

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain-JUnit tests for [isValidDefine]/[defineToFlagToken]/[rewriteDefineFlags]
 * (PLAN.md §4 M3a spec 3): pure functions, no IDE fixture needed.
 */
class RtlumeDefineFlagsTest {

    @Test
    fun `bare NAME is valid`() {
        assertTrue(isValidDefine("WIDTH"))
    }

    @Test
    fun `NAME=VALUE is valid`() {
        assertTrue(isValidDefine("WIDTH=8"))
    }

    @Test
    fun `name starting with a digit is invalid`() {
        assertFalse(isValidDefine("8BIT"))
    }

    @Test
    fun `empty name is invalid`() {
        assertFalse(isValidDefine("=8"))
    }

    @Test
    fun `name with a dash is invalid`() {
        assertFalse(isValidDefine("WIDTH-X"))
    }

    @Test
    fun `value with whitespace is invalid`() {
        assertFalse(isValidDefine("WIDTH=8 9"))
    }

    @Test
    fun `value with an internal equals sign is valid - only the first equals splits`() {
        assertTrue(isValidDefine("EXPR=1==1"))
    }

    @Test
    fun `defineToFlagToken formats bare and valued defines`() {
        assertEquals("-DWIDTH", defineToFlagToken("WIDTH"))
        assertEquals("-DWIDTH=8", defineToFlagToken("WIDTH=8"))
    }

    @Test
    fun `rewriteDefineFlags appends to empty flags`() {
        assertEquals("-DFOO", rewriteDefineFlags("", emptyList(), listOf("FOO")))
    }

    @Test
    fun `rewriteDefineFlags preserves hand-written flags untouched`() {
        assertEquals(
            "--single-unit -DFOO",
            rewriteDefineFlags("--single-unit", emptyList(), listOf("FOO")),
        )
    }

    @Test
    fun `rewriteDefineFlags removes exactly the previously written tokens`() {
        val result = rewriteDefineFlags("--single-unit -DOLD -DKEEP=1", listOf("-DOLD"), listOf("NEW"))
        assertEquals("--single-unit -DKEEP=1 -DNEW", result)
    }

    @Test
    fun `rewriteDefineFlags removes a duplicated previously-written token only once`() {
        // Two flags that happen to look identical to a previously-written token:
        // one was ours, one was hand-written after it by coincidence. Only one
        // is removed, matching "each removed once, exact match" (spec 3).
        val result = rewriteDefineFlags("-DFOO -DFOO", listOf("-DFOO"), emptyList())
        assertEquals("-DFOO", result)
    }

    @Test
    fun `rewriteDefineFlags collapses runs of whitespace between existing tokens`() {
        val result = rewriteDefineFlags("-DA   -DB", emptyList(), emptyList())
        assertEquals("-DA -DB", result)
    }

    @Test
    fun `rewriteDefineFlags with no defines and nothing previously written is unchanged`() {
        assertEquals("--single-unit", rewriteDefineFlags("--single-unit", emptyList(), emptyList()))
    }

    @Test
    fun `rewriteDefineFlags clearing all defines removes only the previously written tokens`() {
        val result = rewriteDefineFlags("--single-unit -DFOO -DBAR", listOf("-DFOO", "-DBAR"), emptyList())
        assertEquals("--single-unit", result)
    }
}
