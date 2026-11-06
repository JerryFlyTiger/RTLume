package dev.rtlume.schematic

import junit.framework.TestCase

/** PLAN.md M23-A1: yosys `src` attribute parsing. */
class YosysSrcTest : TestCase() {

    fun testSingleRange() {
        assertEquals(YosysSrcLocation("top.sv", 20, 14, 20, 19), YosysSrc.parse("top.sv:20.14-20.19"))
    }

    fun testMultiLineRange() {
        assertEquals(YosysSrcLocation("a/b.sv", 4, 1, 17, 10), YosysSrc.parse("a/b.sv:4.1-17.10"))
    }

    fun testLineOnly() {
        assertEquals(YosysSrcLocation("x.sv", 7, 1, 7, 1), YosysSrc.parse("x.sv:7"))
    }

    fun testLineAndColumn() {
        assertEquals(YosysSrcLocation("x.sv", 7, 3, 7, 3), YosysSrc.parse("x.sv:7.3"))
    }

    fun testFirstSegmentOfMergedSrc() {
        assertEquals(YosysSrcLocation("a.sv", 1, 2, 3, 4), YosysSrc.parse("a.sv:1.2-3.4|b.sv:5.1-5.9"))
    }

    fun testSkipsUnparsableLeadingSegment() {
        assertEquals(YosysSrcLocation("b.sv", 5, 1, 5, 9), YosysSrc.parse("garbage|b.sv:5.1-5.9"))
    }

    fun testPathContainingColonSplitsFromTheRight() {
        assertEquals(YosysSrcLocation("C:/proj/a.sv", 2, 3, 4, 5), YosysSrc.parse("C:/proj/a.sv:2.3-4.5"))
        assertEquals(YosysSrcLocation("we:ird:name.sv", 9, 1, 9, 1), YosysSrc.parse("we:ird:name.sv:9"))
    }

    fun testZeroLineOrColumnReturnsNull() {
        assertNull(YosysSrc.parse("top.sv:0.1-1.1"))
        assertNull(YosysSrc.parse("top.sv:1.0-1.1"))
        assertNull(YosysSrc.parse("top.sv:1.1-0.1"))
        assertNull(YosysSrc.parse("top.sv:1.1-1.0"))
        assertNull(YosysSrc.parse("top.sv:0.0-0.0"))
    }

    fun testBadFormatsReturnNull() {
        for (s in listOf("", "nocolon", ":1.1-1.2", "a.sv:", "a.sv:x.y-z.w", "a.sv:1.2-", "a.sv:1.2.3", "a.sv:99999999999", "|", "a.sv:-1")) {
            assertNull("expected null: '$s'", YosysSrc.parse(s))
        }
    }
}
