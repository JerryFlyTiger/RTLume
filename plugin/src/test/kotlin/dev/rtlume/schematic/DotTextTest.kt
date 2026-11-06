package dev.rtlume.schematic

import junit.framework.TestCase

/** PLAN.md M23-A1: dot string escaping in [DotText]. */
class DotTextTest : TestCase() {

    fun testQuotedEscapesNewlineAndDropsCarriageReturn() {
        assertEquals("\"a\\nb\"", DotText.quoted("a\nb"))
        assertEquals("\"ab\"", DotText.quoted("a\rb"))
        assertEquals("\"a\\nb\"", DotText.quoted("a\r\nb"))
    }

    fun testRecordFieldEscapesNewlineAndDropsCarriageReturn() {
        assertEquals("a\\nb", DotText.recordField("a\nb"))
        assertEquals("ab", DotText.recordField("a\rb"))
        assertEquals("a\\nb", DotText.recordField("a\r\nb"))
    }
}
