package dev.rtlume.run.cocotb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RtlumeCocotbTestLocationsTest {

    private val source = """
        import cocotb

        @cocotb.test()
        async def first(dut):
            pass

        @cocotb.test()
        def sync_one( dut ):
            pass

        class K:
            async def  spaced  (self):
                pass

        async def first_extra(dut):
            pass

        async def first(dut):
            pass
    """.trimIndent()

    @Test
    fun lastDefWins() = assertEquals(17, RtlumeCocotbTestLocations.findDefLine(source, "first"))

    @Test
    fun findsAsyncDef() = assertEquals(0, RtlumeCocotbTestLocations.findDefLine("async def solo(dut):\n", "solo"))

    @Test
    fun defWithoutSpaceBeforeNameIsNotAMatch() {
        assertNull(RtlumeCocotbTestLocations.findDefLine("deffirst(x)\n", "first"))
        assertNull(RtlumeCocotbTestLocations.findDefLine("asyncdef first(x)\n", "first"))
    }

    @Test
    fun findsPlainDefWithSpacesInsideParens() = assertEquals(7, RtlumeCocotbTestLocations.findDefLine(source, "sync_one"))

    @Test
    fun findDefLineStripsParametrizeSuffix() {
        assertEquals(17, RtlumeCocotbTestLocations.findDefLine(source, "first/rate=1.5/label=two words"))
        assertEquals(7, RtlumeCocotbTestLocations.findDefLine(source, "sync_one/x=1"))
    }

    @Test
    fun findsIndentedDefWithExtraSpaces() = assertEquals(11, RtlumeCocotbTestLocations.findDefLine(source, "spaced"))

    @Test
    fun prefixOfALongerNameIsNotAMatch() {
        assertEquals(14, RtlumeCocotbTestLocations.findDefLine(source, "first_extra"))
        assertNull(RtlumeCocotbTestLocations.findDefLine(source, "firs"))
    }

    @Test
    fun missingIsNull() = assertNull(RtlumeCocotbTestLocations.findDefLine(source, "nope"))

    @Test
    fun nameIsEscaped() {
        assertNull(RtlumeCocotbTestLocations.findDefLine("def aXb(dut):\n", "a.b"))
    }

    @Test
    fun candidatePaths() {
        assertEquals(
            listOf("tests/test_dff.py", "tests/test_dff/__init__.py"),
            RtlumeCocotbTestLocations.candidatePaths("tests.test_dff"),
        )
        assertEquals(listOf("test_dff.py", "test_dff/__init__.py"), RtlumeCocotbTestLocations.candidatePaths("test_dff"))
        assertEquals(emptyList<String>(), RtlumeCocotbTestLocations.candidatePaths(""))
    }

    @Test
    fun candidatePathsStayInsideTheRoot() {
        for (module in listOf("..x", ".x", "a..b", "/etc.passwd", "../x", "a/../b")) {
            assertEquals(module, emptyList<String>(), RtlumeCocotbTestLocations.candidatePaths(module))
        }
    }
}
