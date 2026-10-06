package dev.rtlume.lang

import com.intellij.ide.fileTemplates.FileTemplateManager
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiDocumentManager
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.run.iverilog.RtlumeIverilogPathResolver
import dev.rtlume.run.iverilog.RtlumeVvpPathResolver
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Creates a file from each New > SystemVerilog/Verilog File template through
 * [RtlumeCreateHdlFileAction.createFile] (the real creation path, including the
 * platform's Velocity expansion and any post-create reformat) in the light fixture,
 * then compiles the resulting document text with a real iverilog (SV `-g2012`,
 * Verilog `-g2005`). All failures are collected and asserted once.
 * `test template set equals the compile list` compares the real registered internal
 * templates (SV * / Verilog *) with the compile list, so a template registered in
 * plugin.xml but not added here fails (PLAN.md §4 M13-2). Fails (does not skip)
 * without iverilog. Registered in dev/check-real-server-tests.sh.
 *
 * Limits: `-g2005` does NOT reject `logic` (iverilog accepts it there), so the
 * "Verilog template has no logic" guarantee is held by RtlumeCreateHdlFileActionTest,
 * not by this test.
 */
class RealIverilogFileTemplateTest : RtlumePlatformTestCase() {

    private lateinit var tmpDir: Path

    private val svTemplates = listOf("SV Module", "SV Interface", "SV Package", "SV Testbench")
    private val vTemplates = listOf("Verilog Module")

    override fun setUp() {
        super.setUp()
        tmpDir = Files.createTempDirectory("rtlume-ft")
    }

    override fun tearDown() {
        try {
            tmpDir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    /** The text the user actually gets: document of the file created by the action. */
    private fun createdText(template: String, name: String): String {
        val dir: PsiDirectory = myFixture.psiManager.findDirectory(myFixture.tempDirFixture.findOrCreateDir("hdl"))!!
        val file = RtlumeCreateHdlFileAction().createFile(name, template, dir)!!
        val doc = PsiDocumentManager.getInstance(project).getDocument(file)
        return doc?.text ?: file.text
    }

    private fun requireTool(name: String, resolution: RtlumeExecutablePathResolver.Resolution): String =
        (resolution as? RtlumeExecutablePathResolver.Resolution.Found)?.path
            ?: error("$name not found on PATH (brew install icarus-verilog / apt-get install iverilog); this test must fail, not skip.")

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

    private fun compile(template: String, ext: String, flag: String, failures: MutableList<String>) {
        val iverilog = requireTool("iverilog", RtlumeIverilogPathResolver.resolve())
        val body = createdText(template, "demo_" + template.replace(' ', '_'))
        // interface/package declare no module, and iverilog refuses a design with no top level.
        val extra = if (template == "SV Interface" || template == "SV Package") "\nmodule wrap_top;\nendmodule\n" else ""
        val source = body + extra
        val base = template.replace(' ', '_')
        val src = tmpDir.resolve("$base.$ext")
        Files.writeString(src, source)
        val out = tmpDir.resolve("$base.vvp")
        val (exit, output) = run(listOf(iverilog, flag, "-o", out.toString(), src.toString()))
        if (exit != 0) {
            failures += "iverilog failed for '$template' (exit $exit):\n$output\n--- source ---\n$source"
            return
        }
        if (template == "SV Testbench") {
            val (vexit, voutput) = run(listOf(requireTool("vvp", RtlumeVvpPathResolver.resolve()), out.toString()))
            if (vexit != 0) failures += "vvp failed for '$template' (exit $vexit): $voutput"
            else if (!voutput.contains("\$finish")) failures += "testbench output should mention \$finish: $voutput"
        }
    }

    private fun assertNoFailures(failures: List<String>) {
        if (failures.isNotEmpty()) fail("${failures.size} template(s) failed:\n\n" + failures.joinToString("\n\n"))
    }

    fun `test template set equals the compile list`() {
        val registered = FileTemplateManager.getInstance(project).internalTemplates.map { it.name }
            .filter { it.startsWith("SV ") || it.startsWith("Verilog ") }.toSortedSet()
        assertEquals((svTemplates + vTemplates).toSortedSet(), registered)
    }

    fun `test SV file templates compile with iverilog g2012`() {
        val failures = mutableListOf<String>()
        for (t in svTemplates) compile(t, "sv", "-g2012", failures)
        assertNoFailures(failures)
    }

    fun `test Verilog file templates compile with iverilog g2005`() {
        val failures = mutableListOf<String>()
        for (t in vTemplates) compile(t, "v", "-g2005", failures)
        assertNoFailures(failures)
    }
}
