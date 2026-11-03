package dev.rtlume.run.cocotb

import com.intellij.execution.ExecutionResult
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.testframework.sm.runner.SMTRunnerConsoleProperties
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerConsoleView
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.exec.RtlumeExecutableWarmup
import dev.rtlume.settings.RtlumeSettings
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * PLAN.md M22-C1a: drives a real make, a real cocotb 2.x and a real iverilog through
 * [RtlumeCocotbRunProfileState] and asserts the test tree. Every other cocotb test uses a fake make
 * or a log fixture. Requires `make`, `cocotb-config` and `iverilog` on PATH (settings left empty,
 * so this is the lookup the product does); fails (does not skip) if one is missing.
 *
 * The "Makefile missing" case: [RtlumeCocotbRunConfiguration.checkConfiguration] only warns
 * (`RtlumeCocotbRunConfigurationTest.testCheckConfigurationOnlyWarnsWithoutMakefile` covers that), so
 * the run itself goes to make, and the real make's message is what is asserted here.
 */
class RealCocotbRunConfigurationTest : RtlumePlatformTestCase() {

    private val tempDirs = mutableListOf<Path>()
    private var savedMakePath: String? = null
    private var savedCocotbConfigPath: String? = null
    private var preexistingChildPids: Set<Long> = emptySet()

    override fun setUp() {
        super.setUp()
        preexistingChildPids = ProcessHandle.current().descendants().map { it.pid() }.toList().toSet()
        savedMakePath = RtlumeSettings.getInstance().makePath
        savedCocotbConfigPath = RtlumeSettings.getInstance().cocotbConfigPath
        RtlumeSettings.getInstance().makePath = ""
        RtlumeSettings.getInstance().cocotbConfigPath = ""
        // Resolved after the overrides are cleared, so these are the PATH lookups the product will do.
        for ((name, resolution) in listOf("make" to RtlumeMakePathResolver.resolve(), "cocotb-config" to RtlumeCocotbConfigPathResolver.resolve())) {
            if (resolution !is RtlumeExecutablePathResolver.Resolution.Found) {
                fail("$name not found on PATH (uv tool install cocotb); this test must fail, not skip.")
            } else {
                RtlumeExecutableWarmup.warmUp(resolution.path)
            }
        }
        val cocotbConfig = RtlumeCocotbConfigPathResolver.resolve() as RtlumeExecutablePathResolver.Resolution.Found
        // stderr is dropped so a warning printed before the version can't fail the check.
        val version = ProcessBuilder(cocotbConfig.path, "--version").redirectError(ProcessBuilder.Redirect.DISCARD).start()
        // Wait before reading: readText() blocks until EOF, so a hung cocotb-config would never reach the timeout.
        // The output is a few bytes, well below the pipe buffer, so waiting first cannot deadlock.
        if (!version.waitFor(60, TimeUnit.SECONDS)) {
            version.destroyForcibly()
            fail("cocotb-config --version did not finish within 60s")
        }
        val versionText = version.inputStream.bufferedReader().use { it.readText() }.trim()
        if (!versionText.startsWith("2.")) fail("cocotb 2.x required, found: $versionText")
        val iverilog = RtlumeExecutablePathResolver.resolve("iverilog", "")
        if (iverilog !is RtlumeExecutablePathResolver.Resolution.Found) fail("iverilog not found on PATH; this test must fail, not skip.")
    }

    override fun tearDown() {
        var failure: Throwable? = null
        fun step(block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                failure?.addSuppressed(t) ?: run { failure = t }
            }
        }
        savedMakePath?.let { saved -> step { RtlumeSettings.getInstance().makePath = saved } }
        savedCocotbConfigPath?.let { saved -> step { RtlumeSettings.getInstance().cocotbConfigPath = saved } }
        step {
            val leaked = ProcessHandle.current().descendants()
                .filter { it.pid() !in preexistingChildPids && it.isAlive }
                .filter { p ->
                    val name = p.info().command().orElse("").substringAfterLast('/')
                    name == "make" || name == "vvp" || name == "iverilog" || name.startsWith("python")
                }
                .toList()
            val described = leaked.map { "${it.pid()} ${it.info().commandLine().orElse("?")}" }
            leaked.forEach { it.destroyForcibly() }
            if (leaked.isNotEmpty()) throw AssertionError("leaked process(es): $described")
        }
        tempDirs.forEach { d ->
            step {
                if (!d.toFile().deleteRecursively() || Files.exists(d)) throw AssertionError("could not delete temp dir $d")
            }
        }
        try {
            super.tearDown()
        } catch (t: Throwable) {
            failure?.addSuppressed(t) ?: run { failure = t }
        }
        failure?.let { throw it }
    }

    private class Run(val console: SMTRunnerConsoleView, val exit: Int, val text: String)

    // ---- 1. pass / fail / skip in two modules ----

    fun testTestTreeOfARealPassFailSkipRun() {
        val dir = newProject(modules = "test_dff,tests.test_sub")
        val dffPy = dir.resolve("test_dff.py")
        VfsRootAccess.allowRootAccess(testRootDisposable, dir.toString())
        Files.writeString(dffPy, TEST_DFF)
        Files.createDirectory(dir.resolve("tests"))
        Files.writeString(dir.resolve("tests").resolve("__init__.py"), "")
        Files.writeString(dir.resolve("tests").resolve("test_sub.py"), TEST_SUB)

        val run = runWithTree(newConfiguration(dir))

        val root = run.console.resultsViewer.testsRootNode
        assertTrue("expected make rc 2 (a test failed), was ${run.exit}", run.exit == 2) // cocotb's Makefile fails the build on a failed test
        val tree = root.children.flatMap { it.tree() }
        assertEquals(
            "$tree; output: ${run.text}",
            listOf(
                "test_dff:defect",
                "  passes:passed",
                "  fails:defect",
                "  skipped:ignored",
                "tests.test_sub:defect",
                "  sub_ok:passed",
                "  sub_raises:defect",
            ),
            tree,
        )
        val failed = root.children.single { it.name == "test_dff" }.children.single { it.name == "fails" }
        assertTrue("message: ${failed.errorMessage}", failed.errorMessage!!.contains("q should be 1"))
        assertTrue("stacktrace: ${failed.stacktrace}", failed.stacktrace!!.contains("AssertionError"))
        val raised = root.children.single { it.name == "tests.test_sub" }.children.single { it.name == "sub_raises" }
        assertTrue("message: ${raised.errorMessage}", raised.errorMessage!!.contains("boom in sub"))

        // The locator's location is the `def` line; the expected line is computed from the text that was written.
        val scope = GlobalSearchScope.allScope(project)
        val location = failed.getLocation(project, scope) ?: throw AssertionError("no location for fails")
        assertEquals(dffPy, Path.of(location.virtualFile!!.path))
        val expected = TEST_DFF.lines().indexOfFirst { it.startsWith("async def fails(") }
        assertTrue("no def fails in the written file", expected >= 0)
        assertEquals(expected, (location.navigatable as OpenFileDescriptor).line)
        // Double-clicking the failed node opens the traceback frame (the assert line), not the def line.
        val navigatable = failed.getDescriptor(location, run.console.properties)
        assertTrue("descriptor: $navigatable", navigatable is SMTRunnerConsoleProperties.FileHyperlinkNavigatable)
        val target = (navigatable as SMTRunnerConsoleProperties.FileHyperlinkNavigatable).openFileDescriptor!!
        assertEquals(dffPy, Path.of(target.file.path))
        val targetLine = if (target.line >= 0) target.line
        else FileDocumentManager.getInstance().getDocument(target.file)!!.getLineNumber(target.offset)
        val assertLine = TEST_DFF.lines().indexOfFirst { it.trim() == "assert dut.q.value == 1, \"q should be 1\"" }
        assertTrue("no assert line in the written file", assertLine >= 0)
        assertEquals(assertLine, targetLine)

        val raisedLocation = raised.getLocation(project, scope) ?: throw AssertionError("no location for sub_raises")
        assertEquals(dir.resolve("tests").resolve("test_sub.py"), Path.of(raisedLocation.virtualFile!!.path))
        val raisedExpected = TEST_SUB.lines().indexOfFirst { it.startsWith("async def sub_raises(") }
        assertTrue("no def sub_raises in the written file", raisedExpected >= 0)
        assertEquals(raisedExpected, (raisedLocation.navigatable as OpenFileDescriptor).line)
    }

    // ---- 2. R6: `$` survives make ----

    fun testSingleTestFilterRunsOnlyThatTestThroughMake() {
        val dir = newProject(modules = "test_pre")
        Files.writeString(dir.resolve("test_pre.py"), TEST_PREFIX)
        val c = newConfiguration(dir)
        // Without the `$$` that makeArgument writes, make eats the `$` and `^test_pre.test_a` also matches test_ab.
        c.testFilter = RtlumeCocotbTestFilter.forSingleTest("test_pre", "test_a")!!

        val run = runWithTree(c)

        val tree = run.console.resultsViewer.testsRootNode.children.flatMap { it.tree() }
        assertEquals("$tree; output: ${run.text}", listOf("test_pre:passed", "  test_a:passed"), tree)
    }

    // ---- 3. build failure ----

    fun testVerilogSyntaxErrorEndsWithoutTestsAndShowsIverilogError() {
        val dir = newProject(modules = "test_dff")
        Files.writeString(dir.resolve("dff.sv"), "module dff(input logic clk;\nendmodule\n")
        Files.writeString(dir.resolve("test_dff.py"), TEST_DFF)

        val run = runWithTree(newConfiguration(dir))

        val root = run.console.resultsViewer.testsRootNode
        assertTrue("tests ran: ${root.children.map { it.name }}", root.children.isEmpty())
        assertTrue("make rc was ${run.exit}; output: ${run.text}", run.exit != 0)
        assertTrue("no iverilog error line: ${run.text}", Regex("""dff\.sv:\d+: .*error""").containsMatchIn(run.text))
    }

    // ---- 4. no Makefile ----

    fun testDirectoryWithoutMakefileEndsWithMakesMessage() {
        val dir = Files.createTempDirectory("rtlume-real-cocotb-test").toRealPath().also { tempDirs.add(it) }

        val run = runWithTree(newConfiguration(dir))

        val root = run.console.resultsViewer.testsRootNode
        assertTrue(root.children.isEmpty())
        assertTrue("make rc was ${run.exit}", run.exit != 0)
        assertTrue("no make message: ${run.text}", run.text.contains("No targets specified and no makefile found"))
    }

    // ---- helpers ----

    private fun newProject(modules: String): Path {
        val dir = Files.createTempDirectory("rtlume-real-cocotb-test").toRealPath().also { tempDirs.add(it) }
        Files.writeString(dir.resolve("dff.sv"), DFF_SV)
        Files.writeString(
            dir.resolve("Makefile"),
            "SIM = icarus\nTOPLEVEL_LANG = verilog\nVERILOG_SOURCES = \$(PWD)/dff.sv\nCOMPILE_ARGS += -g2012\n" +
                "COCOTB_TOPLEVEL = dff\nCOCOTB_TEST_MODULES = $modules\nexport PYTHONPATH := \$(PWD):\$(PYTHONPATH)\n" +
                "include \$(shell cocotb-config --makefiles)/Makefile.sim\n",
        )
        return dir
    }

    private fun newConfiguration(workingDirectory: Path): RtlumeCocotbRunConfiguration {
        val c = RtlumeCocotbRunConfiguration(project, RtlumeCocotbConfigurationType.getInstance(), "real-cocotb")
        c.workingDirectory = workingDirectory.toString()
        return c
    }

    private fun SMTestProxy.tree(): List<String> {
        val state = when {
            isInProgress -> "running"
            isPassed -> "passed"
            isIgnored -> "ignored" // checked first: isDefect is true for an ignored node too
            isDefect -> "defect"
            else -> "other"
        }
        return listOf("$name:$state") + children.flatMap { c -> c.tree().map { "  $it" } }
    }

    private fun execute(configuration: RtlumeCocotbRunConfiguration): ExecutionResult {
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(configuration).build()
        val state = configuration.getState(executor, environment) as RtlumeCocotbRunProfileState
        val result = state.execute(executor, environment.runner)
        Disposer.register(testRootDisposable, result.executionConsole)
        return result
    }

    /** Runs to the end of the process and of the test tree. Console text is what the process printed. */
    private fun runWithTree(configuration: RtlumeCocotbRunConfiguration): Run {
        val result = execute(configuration)
        val console = result.executionConsole as SMTRunnerConsoleView
        console.component
        val handler = result.processHandler!!
        val output = StringBuilder()
        val exitCode = AtomicInteger(Int.MIN_VALUE)
        handler.addProcessListener(
            object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    synchronized(output) { output.append(event.text) }
                }

                override fun processTerminated(event: ProcessEvent) {
                    exitCode.set(event.exitCode)
                }
            },
        )
        handler.startNotify()
        val finished = handler.waitFor(WAIT_SECONDS * 1000)
        if (!finished) {
            handler.destroyProcess()
            handler.waitFor(10_000)
        }
        val text = synchronized(output) { output.toString() }
        assertTrue("process did not terminate within ${WAIT_SECONDS}s, output so far: $text", finished)
        PlatformTestUtil.waitWithEventsDispatching("the test tree didn't finish; output: $text", { console.resultsViewer.testsRootNode.isFinal }, 30)
        return Run(console, exitCode.get(), text)
    }

    private companion object {
        /** A ceiling, not an expected time (macOS first-exec stalls, iverilog compile). */
        const val WAIT_SECONDS = 120L

        const val DFF_SV = "module dff(input logic clk, input logic d, output logic q);\n  always_ff @(posedge clk) q <= d;\nendmodule\n"

        const val TEST_DFF = """import cocotb
from cocotb.clock import Clock
from cocotb.triggers import RisingEdge, FallingEdge


async def _tick(dut, d):
    cocotb.start_soon(Clock(dut.clk, 10, unit="ns").start(start_high=False))
    dut.d.value = d
    await RisingEdge(dut.clk)
    await FallingEdge(dut.clk)


@cocotb.test()
async def passes(dut):
    print("hello from passes")
    await _tick(dut, 1)
    assert dut.q.value == 1


@cocotb.test()
async def fails(dut):
    await _tick(dut, 0)
    assert dut.q.value == 1, "q should be 1"


@cocotb.test(skip=True)
async def skipped(dut):
    pass
"""

        const val TEST_SUB = """import cocotb
from cocotb.triggers import Timer


@cocotb.test()
async def sub_ok(dut):
    await Timer(1, unit="ns")


@cocotb.test()
async def sub_raises(dut):
    await Timer(1, unit="ns")
    raise ValueError("boom in sub")
"""

        /** `test_a` is a prefix of `test_ab`. */
        const val TEST_PREFIX = """import cocotb
from cocotb.triggers import Timer


@cocotb.test()
async def test_a(dut):
    await Timer(1, unit="ns")


@cocotb.test()
async def test_ab(dut):
    await Timer(1, unit="ns")
"""
    }
}
