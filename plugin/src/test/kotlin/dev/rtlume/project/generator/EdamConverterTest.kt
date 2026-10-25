package dev.rtlume.project.generator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Path
import java.nio.file.Paths

class EdamConverterTest {
    private val work: Path = Paths.get("/work/work root")

    private fun p(s: String): Path = Paths.get(s)

    private fun fixture(name: String): String =
        javaClass.getResource("/m18/$name")!!.readText()

    private fun conv(yaml: String) = EdamConverter.convert(yaml, work)

    private fun assertBad(yaml: String) {
        try {
            conv(yaml)
            fail("expected GeneratedFilelistException for: ${yaml.take(200)} (${yaml.length} chars)")
        } catch (e: GeneratedFilelistException) {
            // expected
        }
    }

    // --- fixtures ------------------------------------------------------

    @Test
    fun `fixture with parameters`() {
        val r = conv(fixture("probe_0.1.eda.yml"))
        assertEquals(listOf(p("/work/proj dir/inc")), r.incdirs)
        assertEquals(listOf(p("/work/proj dir/rtl/leaf.sv"), p("/work/proj dir/rtl/top.sv")), r.sources)
        assertEquals(listOf(p("/work/proj dir/rtl/e.vhd")), r.skipped)
        assertEquals(linkedMapOf<String, String?>("WIDTH" to "4", "FLAG" to "1"), r.defines)
    }

    @Test
    fun `flow fixture without parameters`() {
        val r = conv(fixture("probe_0.1.flowt.eda.yml"))
        assertEquals(listOf(p("/work/proj dir/inc")), r.incdirs)
        assertEquals(2, r.sources.size)
        assertEquals(listOf(p("/work/proj dir/rtl/e.vhd")), r.skipped)
        assertTrue(r.defines.isEmpty())
    }

    // --- edge cases ----------------------------------------------------

    @Test
    fun `bool false is 0 and string default is kept`() {
        val r = conv(
            """
            parameters:
              A: {paramtype: vlogdefine, default: false}
              B: {paramtype: vlogdefine, default: "hello world"}
              C: {paramtype: vlogdefine, default: 1.5}
              D: {paramtype: vlogdefine, default: 12345678901}
              E: {paramtype: plusarg, default: 1}
              F: {paramtype: vlogdefine}
            """.trimIndent(),
        )
        assertEquals(linkedMapOf<String, String?>("A" to "0", "B" to "hello world", "C" to "1.5", "D" to "12345678901"), r.defines)
    }

    @Test
    fun `file_type with version suffix is accepted and others skipped`() {
        val r = conv(
            """
            files:
            - {name: a.sv, file_type: systemVerilogSource-2017}
            - {name: b.v, file_type: verilogSource-2005}
            - {name: c.vhd, file_type: vhdlSource}
            - {name: d.sv}
            """.trimIndent(),
        )
        assertEquals(listOf(p("/work/work root/a.sv"), p("/work/work root/b.v")), r.sources)
        assertEquals(listOf(p("/work/work root/c.vhd"), p("/work/work root/d.sv")), r.skipped)
    }

    @Test
    fun `include_path is used when given and file dir otherwise`() {
        val r = conv(
            """
            files:
            - {name: ../x/a.svh, file_type: systemVerilogSource, is_include_file: true, include_path: ../inc}
            - {name: ../y/b.svh, file_type: systemVerilogSource, is_include_file: true}
            - {name: ../z/c.svh, file_type: systemVerilogSource, is_include_file: false}
            """.trimIndent(),
        )
        assertEquals(listOf(p("/work/inc"), p("/work/y")), r.incdirs)
        assertEquals(listOf(p("/work/z/c.svh")), r.sources)
    }

    @Test
    fun `duplicate files keep first`() {
        val r = conv(
            """
            files:
            - {name: a.sv, file_type: systemVerilogSource}
            - {name: ./a.sv, file_type: systemVerilogSource}
            """.trimIndent(),
        )
        assertEquals(listOf(p("/work/work root/a.sv")), r.sources)
    }

    @Test
    fun `zero sources and missing or null files key do not throw`() {
        assertTrue(conv("files: []").sources.isEmpty())
        assertTrue(conv("files:\n").sources.isEmpty())
        assertTrue(conv("name: x").sources.isEmpty())
        assertTrue(conv("name: x").defines.isEmpty())
    }

    // --- malformed input -----------------------------------------------

    @Test
    fun `yaml syntax error`() = assertBad("files: [a, : :\n  - {")

    @Test
    fun `empty document`() = assertBad("")

    @Test
    fun `top level list`() = assertBad("- a\n- b\n")

    @Test
    fun `files is a string`() = assertBad("files: abc")

    @Test
    fun `file item is a string`() = assertBad("files:\n- abc\n")

    @Test
    fun `name missing`() = assertBad("files:\n- {file_type: systemVerilogSource}\n")

    @Test
    fun `name is a number`() = assertBad("files:\n- {name: 42, file_type: systemVerilogSource}\n")

    @Test
    fun `parameters is a list`() = assertBad("parameters:\n- a\n")

    @Test
    fun `parameter is not a mapping`() = assertBad("parameters:\n  A: 3\n")

    @Test
    fun `default is a list`() = assertBad("parameters:\n  A: {paramtype: vlogdefine, default: [1, 2]}\n")

    @Test
    fun `include file is decided before file_type so user and typeless headers give incdirs`() {
        val r = conv(
            """
            files:
            - {name: ../u/a.svh, file_type: user, is_include_file: true}
            - {name: ../t/b.svh, is_include_file: true}
            """.trimIndent(),
        )
        assertEquals(listOf(p("/work/u"), p("/work/t")), r.incdirs)
        assertTrue(r.sources.isEmpty())
        assertTrue(r.skipped.isEmpty())
    }

    @Test
    fun `two headers in the same directory give one incdir`() {
        val r = conv(
            """
            files:
            - {name: inc/a.svh, file_type: systemVerilogSource, is_include_file: true}
            - {name: inc/b.svh, file_type: systemVerilogSource, is_include_file: true}
            """.trimIndent(),
        )
        assertEquals(listOf(p("/work/work root/inc")), r.incdirs)
    }

    @Test
    fun `empty include_path falls back to the file directory`() {
        val r = conv("files:\n- {name: inc/a.svh, is_include_file: true, include_path: \"\"}\n")
        assertEquals(listOf(p("/work/work root/inc")), r.incdirs)
    }

    @Test
    fun `include_path that is a number throws`() =
        assertBad("files:\n- {name: a.svh, is_include_file: true, include_path: 5}\n")

    @Test
    fun `empty file name throws`() = assertBad("files:\n- {name: \"\", file_type: systemVerilogSource}\n")

    @Test
    fun `empty vlogdefine parameter name throws`() =
        assertBad("parameters:\n  \"\": {paramtype: vlogdefine, default: 1}\n")

    @Test
    fun `NUL in file name throws our exception`() =
        assertBad("files:\n- {name: \"a\\0b\", file_type: systemVerilogSource}\n")

    @Test
    fun `tag int with non numeric text throws our exception`() = assertBad("a: !!int abc")

    // Short comment lines: snakeyaml scans one long comment line superlinearly.
    private fun paddedYaml(mib: Int): String = buildString {
        val line = "# " + "x".repeat(68) + "\n"
        repeat(mib * 1024 * 1024 / line.length + 1) { append(line) }
        append("files:\n- {name: a.sv, file_type: systemVerilogSource}\n")
    }

    @Test
    fun `document over the 3 MiB snakeyaml default is accepted`() =
        assertEquals(listOf(p("/work/work root/a.sv")), conv(paddedYaml(4)).sources)

    @Test
    fun `document over 16 MiB is refused`() = assertBad(paddedYaml(17))

    @Test
    fun `more than 50 collection aliases are still refused`() =
        assertBad("a: &a [1]\nb: [" + List(60) { "*a" }.joinToString(", ") + "]\n")

    @Test
    fun `empty name on a vlogparam is ignored`() =
        assertTrue(conv("parameters:\n  \"\": {paramtype: vlogparam, default: 1}\n").defines.isEmpty())

    @Test
    fun `empty name on a defaultless vlogdefine is ignored`() =
        assertTrue(conv("parameters:\n  \"\": {paramtype: vlogdefine}\n").defines.isEmpty())

    @Test
    fun `unsafe yaml tag is rejected as our exception`() =
        assertBad("files: !!javax.script.ScriptEngineManager [!!java.net.URLClassLoader [[!!java.net.URL [\"http://x/\"]]]]")
}
