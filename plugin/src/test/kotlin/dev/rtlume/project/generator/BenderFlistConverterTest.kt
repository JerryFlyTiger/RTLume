package dev.rtlume.project.generator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Path
import java.nio.file.Paths

class BenderFlistConverterTest {
    private val root: Path = Paths.get("/work/root")

    private fun p(s: String): Path = Paths.get(s)

    private fun fixture(name: String): String =
        javaClass.getResource("/m18/$name")!!.readText()

    @Test
    fun `fixture splits incdirs defines sources and skipped`() {
        val r = BenderFlistConverter.convert(fixture("bender-flist-plus.out"), root)
        assertEquals(listOf(p("/work/proj dir/inc")), r.incdirs)
        assertEquals(linkedMapOf<String, String?>("TARGET_FLIST" to null, "FOO" to "1", "BAR" to null), r.defines)
        assertEquals(listOf(p("/work/proj dir/rtl/leaf.sv"), p("/work/proj dir/rtl/top.sv")), r.sources)
        assertEquals(
            listOf(p("/work/proj dir/rtl/e.vhd"), p("/work/proj dir/rtl/x.tcl"), p("/work/proj dir/inc/defs.svh")),
            r.skipped,
        )
    }

    @Test
    fun `CRLF blank lines and comment lines are handled`() {
        val r = BenderFlistConverter.convert("// header\r\n\r\n   \r\n+define+A=1\r\n/a/b.sv\r\n//c\r\n", root)
        assertEquals(mapOf<String, String?>("A" to "1"), r.defines)
        assertEquals(listOf(p("/a/b.sv")), r.sources)
        assertTrue(r.skipped.isEmpty())
    }

    @Test
    fun `incdir path may contain plus signs`() {
        val r = BenderFlistConverter.convert("+incdir+/a+b/c++/inc\n", root)
        assertEquals(listOf(p("/a+b/c++/inc")), r.incdirs)
    }

    @Test
    fun `define value keeps equals and spaces and empty value is empty string`() {
        val r = BenderFlistConverter.convert("+define+X=a=b c\n+define+N=\n+define+Z\n", root)
        assertEquals(linkedMapOf<String, String?>("X" to "a=b c", "N" to "", "Z" to null), r.defines)
    }

    @Test
    fun `later define of same name overwrites earlier`() {
        val r = BenderFlistConverter.convert("+define+A=1\n+define+A=2\n", root)
        assertEquals(mapOf<String, String?>("A" to "2"), r.defines)
    }

    @Test
    fun `relative paths resolve against root`() {
        val r = BenderFlistConverter.convert("+incdir+inc\nrtl/../rtl/a.sv\n", root)
        assertEquals(listOf(p("/work/root/inc")), r.incdirs)
        assertEquals(listOf(p("/work/root/rtl/a.sv")), r.sources)
    }

    @Test
    fun `duplicate files and incdirs keep the first`() {
        val r = BenderFlistConverter.convert("+incdir+/i\n+incdir+/i\n/a.sv\n/b.sv\n/a.sv\n", root)
        assertEquals(listOf(p("/i")), r.incdirs)
        assertEquals(listOf(p("/a.sv"), p("/b.sv")), r.sources)
    }

    @Test
    fun `extension match is case insensitive and covers v and vp`() {
        val r = BenderFlistConverter.convert("/a.SV\n/b.v\n/c.vp\n/d\n/e.svh\n/f.vh\n", root)
        assertEquals(listOf(p("/a.SV"), p("/b.v"), p("/c.vp")), r.sources)
        assertEquals(listOf(p("/d"), p("/e.svh"), p("/f.vh")), r.skipped)
    }

    private fun assertBad(text: String) {
        try {
            BenderFlistConverter.convert(text, root)
            fail("expected GeneratedFilelistException for: $text")
        } catch (e: GeneratedFilelistException) {
            // expected
        }
    }

    @Test
    fun `empty incdir line throws`() = assertBad("+incdir+\n")

    @Test
    fun `empty define name throws`() = assertBad("+define+=1\n")

    @Test
    fun `NUL in path line throws our exception`() = assertBad("/a/b\u0000c.sv\n")

    @Test
    fun `unknown plus line throws`() {
        try {
            BenderFlistConverter.convert("/a.sv\n+libext+.v\n", root)
            fail("expected exception")
        } catch (e: GeneratedFilelistException) {
            assertTrue(e.message!!.contains("+libext+.v"))
        }
    }
}
