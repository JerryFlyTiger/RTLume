package dev.rtlume.lint

import dev.rtlume.run.filelist.Filelist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plain-JUnit tests for [verilatorLintArgs] (PLAN.md M11 D3). */
class RtlumeVerilatorArgsTest {

    private val fixed = listOf("--lint-only", "-Wall", "-Wno-fatal", "-Wno-DECLFILENAME", "-Wno-MULTITOP", "--timing")

    private fun filelist(
        files: List<String> = emptyList(),
        incdirs: List<String> = emptyList(),
        defines: Map<String, String?> = emptyMap(),
        libdirs: List<String> = emptyList(),
        libexts: List<String> = emptyList(),
        libfiles: List<String> = emptyList(),
        unknownArgs: List<String> = emptyList(),
    ) = Filelist(files, incdirs, defines, libdirs, libexts, libfiles, unknownArgs, emptyList())

    @Test
    fun `empty filelist yields exactly the fixed flags`() {
        assertEquals(fixed, verilatorLintArgs(filelist(), emptyList()))
    }

    @Test
    fun `every field in D3 order`() {
        val fl = filelist(
            files = listOf("/p/a.sv", "/p/b.sv"),
            incdirs = listOf("/p/inc1", "/p/inc2"),
            defines = linkedMapOf("FOO" to null, "BAR" to "2"),
            libdirs = listOf("/p/lib"),
            libexts = listOf(".v", ".sv"),
            libfiles = listOf("/p/l.v"),
        )
        assertEquals(
            fixed + listOf(
                "-I/p/inc1", "-I/p/inc2",
                "-DFOO", "-DBAR=2", "-DME", "-DP=3",
                "-y", "/p/lib",
                "+libext+.v+.sv",
                "-v", "/p/l.v",
                "/p/a.sv", "/p/b.sv",
            ),
            verilatorLintArgs(fl, listOf("ME", "P=3")),
        )
    }

    @Test
    fun `personal defines come after filelist defines`() {
        val args = verilatorLintArgs(filelist(defines = linkedMapOf("A" to null, "B" to "1")), listOf("Z", "Y=2"))
        assertEquals(fixed + listOf("-DA", "-DB=1", "-DZ", "-DY=2"), args)
    }

    @Test
    fun `filelist define order is preserved`() {
        val args = verilatorLintArgs(filelist(defines = linkedMapOf("Z" to null, "A" to null, "M" to null)), emptyList())
        assertEquals(listOf("-DZ", "-DA", "-DM"), args.drop(fixed.size))
    }

    @Test
    fun `file order is preserved and files come last`() {
        val args = verilatorLintArgs(
            filelist(files = listOf("/p/z.sv", "/p/a.sv"), incdirs = listOf("/p/i"), libfiles = listOf("/p/l.v")),
            emptyList(),
        )
        assertEquals(listOf("/p/z.sv", "/p/a.sv"), args.takeLast(2))
        assertTrue(args.indexOf("-I/p/i") < args.indexOf("-v"))
        assertTrue(args.indexOf("-v") < args.indexOf("/p/z.sv"))
    }

    @Test
    fun `unknown args are dropped`() {
        val args = verilatorLintArgs(
            filelist(files = listOf("/p/a.sv"), unknownArgs = listOf("--single-unit", "--top", "x", "-Wno-foo")),
            emptyList(),
        )
        assertEquals(fixed + "/p/a.sv", args)
    }

    @Test
    fun `paths with spaces and chinese stay single tokens`() {
        val args = verilatorLintArgs(
            filelist(
                files = listOf("/p/設計 空白/a.sv"),
                incdirs = listOf("/p/inc dir"),
                libdirs = listOf("/p/lib 目錄"),
            ),
            emptyList(),
        )
        assertTrue(args.contains("-I/p/inc dir"))
        assertEquals("/p/lib 目錄", args[args.indexOf("-y") + 1])
        assertEquals("/p/設計 空白/a.sv", args.last())
    }

    @Test
    fun `fatal warnings stay disabled and no libext token without extensions`() {
        val args = verilatorLintArgs(filelist(files = listOf("/p/a.sv")), emptyList())
        assertTrue(args.contains("-Wno-fatal"))
        assertFalse(args.any { it.startsWith("+libext+") })
        assertFalse(args.contains("--top-module"))
    }
}
