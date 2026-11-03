package dev.rtlume.run.cocotb

import junit.framework.TestCase

/** PLAN.md M22-B1b: which `COCOTB_TEST_FILTER` values survive cocotb's unquoted shell embedding. */
class RtlumeCocotbTestFilterTest : TestCase() {

    fun testSafeFilters() {
        for (f in listOf(
            "test_dff", "^test_dff.passes$", "^pkg.sub.test_a$", "a.*b", "a+", "a?", "[ab]", "x{1,2}", "a,b", "a-b", "^A_9$",
            "$", "^$",
        )) {
            assertTrue("expected safe: $f", RtlumeCocotbTestFilter.isShellSafe(f))
        }
    }

    fun testUnsafeFilters() {
        // The first three are the measured failures (2026-10-31): bash syntax error, make rc 2.
        for (f in listOf(
            "(a)", "a|b", "it's", "a b", "a;b", "a&b", "<a", "a>", "\"a\"", "a\\.b", "`a`", "a\tb", "a\nb",
            "a\$b", "\$a", "a$$", "\$(x)", "a#b", "a=b", "é",
            "~", "a:~", "~a", "!", ":", "/", "%", "@",
        )) {
            assertFalse("expected unsafe: $f", RtlumeCocotbTestFilter.isShellSafe(f))
        }
    }

    fun testEmptyIsSafe() {
        assertTrue(RtlumeCocotbTestFilter.isShellSafe(""))
    }

    fun testDollarOnlyAsLastCharacter() {
        assertTrue(RtlumeCocotbTestFilter.isShellSafe("abc$"))
        assertFalse(RtlumeCocotbTestFilter.isShellSafe("ab\$c"))
        assertFalse(RtlumeCocotbTestFilter.isShellSafe("\$abc"))
        assertFalse(RtlumeCocotbTestFilter.isShellSafe("abc$$"))
    }

    fun testForSingleTest() {
        assertEquals("^test_dff.passes$", RtlumeCocotbTestFilter.forSingleTest("test_dff", "passes"))
        assertEquals("^pkg.sub.test_dff.passes$", RtlumeCocotbTestFilter.forSingleTest("pkg.sub.test_dff", "passes"))
    }

    fun testForSingleTestResultIsAlwaysSafe() {
        val f = RtlumeCocotbTestFilter.forSingleTest("pkg.m", "t_1")
        assertNotNull(f)
        assertTrue(RtlumeCocotbTestFilter.isShellSafe(f!!))
    }

    fun testForSingleTestRejectsUnsafeNames() {
        assertNull(RtlumeCocotbTestFilter.forSingleTest("test dff", "x"))
        assertNull(RtlumeCocotbTestFilter.forSingleTest("m", "a|b"))
        assertNull(RtlumeCocotbTestFilter.forSingleTest("m", "t(1)"))
        assertNull(RtlumeCocotbTestFilter.forSingleTest("m", "it's"))
        assertNull(RtlumeCocotbTestFilter.forSingleTest("m\$x", "t"))
        assertNull(RtlumeCocotbTestFilter.forSingleTest("m", "t$"))
        assertNull(RtlumeCocotbTestFilter.forSingleTest("", "t"))
        assertNull(RtlumeCocotbTestFilter.forSingleTest("m", ""))
    }

    fun testForSingleTestRejectsRegexMetacharacters() {
        // These are shell safe but would not match themselves as a regex.
        assertNull(RtlumeCocotbTestFilter.forSingleTest("m", "a+b"))
        assertNull(RtlumeCocotbTestFilter.forSingleTest("m", "x[1]"))
        assertNull(RtlumeCocotbTestFilter.forSingleTest("m", "a*"))
        assertNull(RtlumeCocotbTestFilter.forSingleTest("m", "t^"))
        assertNull(RtlumeCocotbTestFilter.forSingleTest("p-q", "t"))
        assertNull(RtlumeCocotbTestFilter.forSingleTest("m", "a{2}"))
    }

    fun testForSingleTestAcceptsUppercase() {
        assertEquals("^Mod.Test_A1$", RtlumeCocotbTestFilter.forSingleTest("Mod", "Test_A1"))
    }

    fun testForSingleTestRejectsEachMetacharacterOnItsOwn() {
        for (ch in "?,]}*+^-[{$") {
            assertNull("name with '$ch'", RtlumeCocotbTestFilter.forSingleTest("m", "a${ch}b"))
            assertNull("module with '$ch'", RtlumeCocotbTestFilter.forSingleTest("m${ch}x", "t"))
        }
    }

    fun testMakeArgumentDoublesDollar() {
        assertEquals("COCOTB_TEST_FILTER=^m.t$$", RtlumeCocotbTestFilter.makeArgument("^m.t$"))
        assertEquals("COCOTB_TEST_FILTER=", RtlumeCocotbTestFilter.makeArgument(""))
        assertEquals("COCOTB_TEST_FILTER=a*", RtlumeCocotbTestFilter.makeArgument("a*"))
    }
}
