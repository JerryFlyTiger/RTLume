package dev.rtlume.lang

import com.intellij.codeInsight.template.TemplateManager
import com.intellij.codeInsight.template.impl.TemplateManagerImpl
import com.intellij.codeInsight.template.impl.TemplateSettings
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.run.iverilog.RtlumeIverilogPathResolver
import dev.rtlume.run.iverilog.RtlumeVvpPathResolver
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Expands every RTLume live template through the platform (typing key + Tab,
 * all variables left at their defaults) and compiles the result with a real
 * iverilog, so a template that expands to something a real tool rejects fails
 * here (PLAN.md §4 M13-1 review F1).
 *
 * Fragment-only templates are wrapped in a module that declares the signals
 * the templates use by their DEFAULT variable names (clk, rst_n, q, d, expr,
 * val, n). That coupling is deliberate: if a template default changes, the
 * wrapper below must change with it, otherwise this test fails.
 *
 * `-g2005` catches SV-only syntax (`always_comb`, `unique case`, `i++`,
 * `typedef enum`) in the Verilog templates but not `logic`: iverilog accepts
 * `logic` under `-g2001`/`-g2005` (M13 review 2 #3). That leak is guarded by
 * [RtlumeLiveTemplateTest]'s `assertFalse(contains("logic"))` instead.
 *
 * Every template is compiled and all failures are reported together, so one
 * broken template doesn't hide the next. `test every RTLume template is compiled here`
 * fails when a template is added to the XML without being added to the lists
 * below.
 *
 * Requires iverilog and vvp on PATH; fails (does not skip) if either is
 * missing, same rule as [dev.rtlume.run.filelist.RealIverilogFilelistTest].
 * Registered in dev/check-real-server-tests.sh.
 */
class RealIverilogLiveTemplateTest : RtlumePlatformTestCase() {

    private lateinit var tmpDir: Path

    override fun setUp() {
        super.setUp()
        TemplateManagerImpl.setTemplateTesting(testRootDisposable)
        tmpDir = Files.createTempDirectory("rtlume-lt")
    }

    override fun tearDown() {
        try {
            tmpDir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun expand(fileName: String, key: String): String {
        myFixture.configureByText(fileName, "<caret>")
        myFixture.type("$key\t")
        if (TemplateManager.getInstance(project).getActiveTemplate(myFixture.editor) != null) {
            TemplateManagerImpl.getTemplateState(myFixture.editor)?.gotoEnd(false)
        }
        return myFixture.editor.document.text
    }

    private fun wrapSv(body: String, procedural: Boolean): String {
        val inner = if (procedural) "initial begin\n$body\nend" else body
        return "module wrap_w;\n    logic clk, rst_n, q, d, expr, val;\n    localparam n = 2;\n$inner\nendmodule\n"
    }

    private fun wrapV(body: String, procedural: Boolean): String {
        val inner = if (procedural) "initial begin\n$body\nend" else body
        return "module wrap_w;\n    reg clk, rst_n, expr, val;\n    localparam n = 2;\n$inner\nendmodule\n"
    }

    private fun requireTool(name: String, resolution: RtlumeExecutablePathResolver.Resolution): String =
        (resolution as? RtlumeExecutablePathResolver.Resolution.Found)?.path
            ?: error("$name not found on PATH (brew install icarus-verilog / apt-get install iverilog); this test must fail, not skip.")

    private fun requireIverilog() = requireTool("iverilog", RtlumeIverilogPathResolver.resolve())

    private fun requireVvp() = requireTool("vvp", RtlumeVvpPathResolver.resolve())

    /** Runs [command] with a 30 s limit; returns exit code and combined output. */
    private fun run(command: List<String>): Pair<Int, String> {
        val log = Files.createTempFile(tmpDir, "proc", ".log").toFile()
        val process = ProcessBuilder(command).directory(tmpDir.toFile())
            .redirectErrorStream(true).redirectOutput(log).start()
        process.outputStream.close()
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            // iverilog is a driver that runs ivlpp/ivl as children; kill those too.
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
            fail("timeout running $command:\n${log.readText()}")
        }
        return process.exitValue() to log.readText()
    }

    /** Compiles [source]; returns the .vvp file, or null after adding a message to [failures]. */
    private fun compile(name: String, ext: String, flag: String, source: String, failures: MutableList<String>): File? {
        val iverilog = requireIverilog()
        val src = tmpDir.resolve("$name.$ext")
        Files.writeString(src, source)
        val out = tmpDir.resolve("$name.vvp")
        val (exit, output) = run(listOf(iverilog, flag, "-o", out.toString(), src.toString()))
        if (exit != 0) {
            failures += "iverilog failed for '$name' (exit $exit):\n$output\n--- source ---\n$source"
            return null
        }
        return out.toFile()
    }

    private fun assertNoFailures(failures: List<String>) {
        if (failures.isNotEmpty()) fail("${failures.size} template(s) failed:\n\n" + failures.joinToString("\n\n"))
    }

    // fragment name -> needs a procedural (initial begin ... end) wrapper; false = module-item level
    private val svFragments = mapOf(
        "aff" to false, "ac" to false, "fsm" to false, "gen" to false, "alw" to false, "ini" to false,
        "uc" to true, "case" to true, "beg" to true,
    )
    private val svModules = listOf("mod", "intf", "pkg", "tb")
    private val vFragments = mapOf("alw" to false, "ini" to false, "case" to true, "beg" to true)

    private val vModules = listOf("mod")

    fun `test every RTLume template is compiled here`() {
        val expected = (svFragments.keys + svModules + vFragments.keys + vModules).toSortedSet()
        val registered = TemplateSettings.getInstance().templates
            .filter { it.groupName.startsWith("RTLume") }.map { it.key }.toSortedSet()
        assertEquals("RTLume templates and the compile lists in this test must match", expected, registered)
    }

    fun `test SV templates compile with iverilog g2012`() {
        val failures = mutableListOf<String>()
        for ((key, procedural) in svFragments) {
            compile("sv_$key", "sv", "-g2012", wrapSv(expand("a.sv", key), procedural), failures)
        }
        for (key in svModules) {
            // intf/pkg declare no module, and iverilog refuses a design with no top level.
            val extra = if (key == "intf" || key == "pkg") "module wrap_top;\nendmodule\n" else ""
            val vvp = compile("sv_$key", "sv", "-g2012", expand("a.sv", key) + "\n" + extra, failures)
            if (key == "tb" && vvp != null) {
                val (exit, output) = run(listOf(requireVvp(), vvp.absolutePath))
                if (exit != 0) failures += "vvp failed for 'tb' (exit $exit): $output"
                else if (!output.contains("\$finish")) failures += "tb output should mention \$finish: $output"
            }
        }
        assertNoFailures(failures)
    }

    fun `test Verilog templates compile with iverilog g2005`() {
        val failures = mutableListOf<String>()
        for ((key, procedural) in vFragments) {
            compile("v_$key", "v", "-g2005", wrapV(expand("a.v", key), procedural), failures)
        }
        for (key in vModules) {
            compile("v_$key", "v", "-g2005", expand("a.v", key) + "\n", failures)
        }
        assertNoFailures(failures)
    }
}
