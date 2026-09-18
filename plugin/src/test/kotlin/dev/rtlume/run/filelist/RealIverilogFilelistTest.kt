package dev.rtlume.run.filelist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Drives a real iverilog process (PLAN.md §4 M5a spec 4): parses a
 * slang-dialect `.f` that uses `-F`, `-I` and `-D`, then feeds
 * [toIverilogArgs]'s output through [writeIverilogCommandFile] and
 * `iverilog -c` and asserts it compiles. This is the only check that the
 * emitted command-file content is actually something iverilog accepts, not
 * just something this parser thinks it emitted correctly - see
 * [toIverilogArgs]'s KDoc for why this must go through a command file
 * (`-c`) rather than plain argv.
 *
 * Requires iverilog on PATH; fails (does not skip) if it's missing, same
 * rule as [dev.rtlume.format.RtlumeRealVeribleFormatTest]. Registered in
 * dev/check-real-server-tests.sh so a silently-skipped run can't go green.
 */
class RealIverilogFilelistTest {

    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    @Test
    fun `filelist parsed from a slang-dialect f file compiles with real iverilog`() {
        val iverilog = requireIverilog()

        val root = tmp.root.toPath()
        Files.createDirectories(root.resolve("inc"))
        // -F is resolved relative to the including file's own directory (top.f
        // lives at the root, so "extra.f" here means root/extra.f) - unlike
        // -f, which is always cwd-relative (see FilelistParserTest for that
        // distinction in isolation).
        Files.writeString(root.resolve("top.f"), "-F extra.f\n-I inc\n-D WIDTH=8\ntop.sv\n")
        Files.writeString(root.resolve("extra.f"), "helper.sv\n")
        Files.writeString(root.resolve("inc/incfile.vh"), "// only needs to exist for -I to find it\n")
        Files.writeString(
            root.resolve("top.sv"),
            """
            `include "incfile.vh"
            module top;
                parameter WIDTH_P = `WIDTH;
            endmodule
            """.trimIndent() + "\n",
        )
        Files.writeString(root.resolve("helper.sv"), "module helper;\nendmodule\n")

        val filelist = parseWithRealFs(root, root.resolve("top.f"))
        assertTrue("parser reported diagnostics: ${filelist.diagnostics}", filelist.diagnostics.isEmpty())

        compileAndAssertSuccess(iverilog, root, filelist)
    }

    /**
     * M5a spec 3a: confirmed by hand against the real local iverilog 13.0
     * binary that an unquoted, unescaped space inside a path is read
     * correctly as long as that path is alone on its command-file line (no
     * quoting/escaping syntax was needed, or found to work - `"a file.sv"`
     * and `a\ file.sv` both instead fail with "No such file or directory",
     * i.e. iverilog took the quotes/backslash as literal path characters).
     * [toIverilogArgs] relies on exactly this: one entry per line, written
     * verbatim.
     */
    @Test
    fun `a source path with an embedded space compiles when it is alone on its command-file line`() {
        val iverilog = requireIverilog()

        val root = tmp.root.toPath()
        Files.createDirectories(root.resolve("sp dir"))
        Files.writeString(root.resolve("top.f"), "\"sp dir/with space.sv\"\n")
        Files.writeString(root.resolve("sp dir/with space.sv"), "module top;\nendmodule\n")

        val filelist = parseWithRealFs(root, root.resolve("top.f"))
        assertTrue("parser reported diagnostics: ${filelist.diagnostics}", filelist.diagnostics.isEmpty())
        assertEquals(listOf(root.resolve("sp dir/with space.sv").toString()), filelist.files)

        compileAndAssertSuccess(iverilog, root, filelist)
    }

    /**
     * M5a 第 1 輪冷讀 item 1: real iverilog rejects a module declared twice
     * ('tb' has already been declared), so a diamond `-f` include (the same
     * leaf file reached two different ways) must be de-duplicated - not
     * just the parser's own model of `files`, but the actual command file
     * fed to iverilog.
     */
    @Test
    fun `a diamond -f include compiles - the shared leaf is not declared twice`() {
        val iverilog = requireIverilog()

        val root = tmp.root.toPath()
        Files.writeString(root.resolve("top.f"), "-f a.f -f shared.f\n")
        Files.writeString(root.resolve("a.f"), "-f shared.f\n")
        Files.writeString(root.resolve("shared.f"), "shared.sv\n")
        Files.writeString(root.resolve("shared.sv"), "module shared;\nendmodule\n")

        val filelist = parseWithRealFs(root, root.resolve("top.f"))
        assertTrue("parser reported diagnostics: ${filelist.diagnostics}", filelist.diagnostics.isEmpty())
        assertEquals(listOf(root.resolve("shared.sv").toString()), filelist.files)

        compileAndAssertSuccess(iverilog, root, filelist)
    }

    /**
     * M5a 第 1 輪冷讀 item 3: `+incdir+`, `+define+` and `+libext+` are each a
     * single `+`-prefixed command-file token; a value containing whitespace
     * would silently split into two tokens there (confirmed: the split-off
     * second token then fails as "No such file or directory"), unlike
     * `-y`/`-v`, whose value is fine with an embedded space as long as it is
     * alone on its own line (see the sibling test above). Such a value must
     * be reported as a diagnostic and dropped, not emitted broken.
     */
    @Test
    fun `an incdir value containing a space is reported as a diagnostic and omitted, not emitted broken`() {
        val iverilog = requireIverilog()

        val root = tmp.root.toPath()
        Files.createDirectories(root.resolve("inc dir"))
        Files.writeString(root.resolve("top.f"), "+incdir+\"inc dir\"\ntop.sv\n")
        Files.writeString(root.resolve("top.sv"), "module top;\nendmodule\n")

        val filelist = parseWithRealFs(root, root.resolve("top.f"))
        assertTrue("parser reported diagnostics: ${filelist.diagnostics}", filelist.diagnostics.isEmpty())

        val ivArgs = toIverilogArgs(filelist)
        assertTrue(
            "expected a diagnostic for the space-containing incdir value, got: ${ivArgs.diagnostics}",
            ivArgs.diagnostics.any { it.message.contains("whitespace") },
        )
        assertTrue(
            "the broken +incdir+ line must not be emitted: ${ivArgs.lines}",
            ivArgs.lines.none { it.startsWith("+incdir+") },
        )

        val cmdFile = root.resolve("iverilog_args_${System.nanoTime()}.f")
        writeIverilogCommandFile(ivArgs.lines, cmdFile)

        val outVvp = root.resolve("out_${System.nanoTime()}.vvp")
        val command = listOf(iverilog, "-g2012", "-o", outVvp.toString(), "-c", cmdFile.toString())
        val process = ProcessBuilder(command).redirectErrorStream(false).start()
        process.outputStream.close()
        val stderr = process.errorStream.bufferedReader().use { it.readText() }
        val exit = process.waitFor()
        assertEquals("iverilog failed (exit $exit): $stderr", 0, exit)
    }

    private fun parseWithRealFs(cwd: Path, top: Path) =
        FilelistParser(cwd, System.getenv()) { p -> if (Files.exists(p)) Files.readString(p) else null }.parse(top)

    private fun compileAndAssertSuccess(iverilog: String, root: Path, filelist: Filelist) {
        val ivArgs = toIverilogArgs(filelist)
        assertTrue("toIverilogArgs reported diagnostics: ${ivArgs.diagnostics}", ivArgs.diagnostics.isEmpty())

        val cmdFile = root.resolve("iverilog_args_${System.nanoTime()}.f")
        writeIverilogCommandFile(ivArgs.lines, cmdFile)

        val outVvp = root.resolve("out_${System.nanoTime()}.vvp")
        // PLAN.md §4 M5a spec 3a: -o must still come before the source files,
        // which here are supplied via -c rather than directly on argv.
        val command = listOf(iverilog, "-g2012", "-o", outVvp.toString(), "-c", cmdFile.toString())

        val process = ProcessBuilder(command).redirectErrorStream(false).start()
        process.outputStream.close()
        val stderr = process.errorStream.bufferedReader().use { it.readText() }
        val exit = process.waitFor()

        assertEquals("iverilog failed (exit $exit): $stderr", 0, exit)
    }

    private fun requireIverilog(): String =
        findOnPath("iverilog")
            ?: error("iverilog not found on PATH (brew install icarus-verilog / apt-get install iverilog); this test must fail, not skip.")
}

private fun findOnPath(name: String): String? {
    val path = System.getenv("PATH") ?: return null
    for (dir in path.split(File.pathSeparator)) {
        val candidate = File(dir, name)
        if (candidate.canExecute()) return candidate.absolutePath
    }
    return null
}
