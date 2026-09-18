package dev.rtlume.lsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain-JUnit tests for [shouldSuppressCrossFileFalsePositive]: pure function
 * extracted from [RtlumeLspClientDescriptor] specifically so the dumb-mode
 * branch can be covered without a platform fixture (see the function's
 * KDoc for why `myFixture.doHighlighting()` cannot reach it).
 */
class RtlumeCrossFileFalsePositiveTest {
    @Test
    fun `message that matches neither shape is not suppressed and index is never consulted`() {
        val calls = mutableListOf<String>()
        val result = shouldSuppressCrossFileFalsePositive("expected ';'", isDumb = false) { key ->
            calls.add(key)
            true
        }
        assertFalse(result)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `macro shape in dumb mode is suppressed without consulting index`() {
        val calls = mutableListOf<String>()
        val result = shouldSuppressCrossFileFalsePositive(
            "unknown macro or compiler directive '`MY_MACRO'",
            isDumb = true,
        ) { key ->
            calls.add(key)
            false
        }
        assertTrue(result)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `undeclared identifier shape in dumb mode is suppressed without consulting index`() {
        val calls = mutableListOf<String>()
        val result = shouldSuppressCrossFileFalsePositive(
            "use of undeclared identifier 'byte_t'",
            isDumb = true,
        ) { key ->
            calls.add(key)
            false
        }
        assertTrue(result)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `macro shape in smart mode is suppressed when declared in another file`() {
        val result = shouldSuppressCrossFileFalsePositive(
            "unknown macro or compiler directive '`MY_MACRO'",
            isDumb = false,
        ) { true }
        assertTrue(result)
    }

    @Test
    fun `macro shape in smart mode is not suppressed when not declared elsewhere`() {
        val result = shouldSuppressCrossFileFalsePositive(
            "unknown macro or compiler directive '`MY_MACRO'",
            isDumb = false,
        ) { false }
        assertFalse(result)
    }

    @Test
    fun `undeclared identifier shape passes the exact unit key to the lambda`() {
        val calls = mutableListOf<String>()
        shouldSuppressCrossFileFalsePositive(
            "use of undeclared identifier 'byte_t'",
            isDumb = false,
        ) { key ->
            calls.add(key)
            false
        }
        assertEquals(listOf("unit:byte_t"), calls)
    }

    @Test
    fun `macro shape passes the exact macro key to the lambda`() {
        val calls = mutableListOf<String>()
        shouldSuppressCrossFileFalsePositive(
            "unknown macro or compiler directive '`MY_MACRO'",
            isDumb = false,
        ) { key ->
            calls.add(key)
            false
        }
        assertEquals(listOf("macro:MY_MACRO"), calls)
    }

    @Test
    fun `message that only contains a shape rather than matching it entirely is not suppressed`() {
        val calls = mutableListOf<String>()
        val result = shouldSuppressCrossFileFalsePositive(
            "note: unknown macro or compiler directive '`MY_MACRO'",
            isDumb = false,
        ) { key ->
            calls.add(key)
            true
        }
        assertFalse(result)
        assertTrue(calls.isEmpty())
    }
}
