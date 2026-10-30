package dev.rtlume.run.yosys

import com.intellij.execution.ExecutionResult
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.filters.LazyFileHyperlinkInfo
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.impl.EditorHyperlinkSupport
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.exec.RtlumeExecutableWarmup
import dev.rtlume.settings.RtlumeSettings
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * Drives a real yosys through [RtlumeYosysRunProfileState] end-to-end (PLAN.md M20):
 * synthesis of a small design, `-auto-top`, a syntax error with a clickable
 * `file:line`, the argv of [yosysInvocation] (working directory with a space, relative
 * `-I`, `include`, `-D`) and a missing top. Requires yosys on PATH; fails (does not
 * skip) if it is missing.
 *
 * CI runs the Ubuntu apt yosys (about 0.33), a developer machine a much newer one, so
 * assertions use only the exit code, the `file:line` link and a few stable strings:
 * `Printing statistics` / `=== top ===` (the `stat` output), ``Running command `stat'``
 * (yosys.cc:1246, only for an explicit `-p stat`), `=== design hierarchy ===` (stat.cc:465,
 * only when a top is set and there is more than one module), `Executing HIERARCHY pass`
 * (hierarchy.cc:806) and `Automatically selected` (hierarchy.cc:988-998, printed only when
 * `-auto-top` picks the top); never a full message. Source references are yosys 0.33.
 */
class RealYosysRunConfigurationTest : RtlumePlatformTestCase() {

    private var preexistingChildPids: Set<Long> = emptySet()
    private val tempDirs = mutableListOf<Path>()
    private var savedYosysPath: String? = null

    override fun setUp() {
        super.setUp()
        preexistingChildPids = ProcessHandle.current().descendants().map { it.pid() }.toList().toSet()
        savedYosysPath = RtlumeSettings.getInstance().yosysPath
        RtlumeSettings.getInstance().yosysPath = ""
        // Resolved after the override is cleared, so this checks the PATH lookup the product will use.
        val resolution = RtlumeYosysPathResolver.resolve()
        if (resolution !is RtlumeExecutablePathResolver.Resolution.Found) {
            fail("yosys not found on PATH (brew install yosys / apt-get install yosys); this test must fail, not skip.")
        }
        RtlumeExecutableWarmup.warmUp((resolution as RtlumeExecutablePathResolver.Resolution.Found).path)
    }

    override fun tearDown() {
        // Every step runs even if an earlier one fails, but the first failure is rethrown at the end.
        var failure: Throwable? = null
        fun record(t: Throwable) {
            failure?.addSuppressed(t) ?: run { failure = t }
        }
        fun step(block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                record(t)
            }
        }
        savedYosysPath?.let { saved -> step { RtlumeSettings.getInstance().yosysPath = saved } }
        step {
            val leaked = ProcessHandle.current().descendants()
                .filter { it.pid() !in preexistingChildPids && it.isAlive }
                .filter { it.info().command().orElse("").substringAfterLast('/').startsWith("yosys") }
                .toList()
            val described = leaked.map { "${it.pid()} ${it.info().commandLine().orElse("?")}" }
            leaked.forEach { it.destroyForcibly() }
            if (leaked.isNotEmpty()) throw AssertionError("leaked yosys process(es): $described")
        }
        tempDirs.forEach { d ->
            step {
                if (!d.toFile().deleteRecursively() || Files.exists(d)) throw AssertionError("could not delete temp dir $d")
            }
        }
        try {
            super.tearDown()
        } catch (t: Throwable) {
            record(t)
        }
        failure?.let { throw it }
    }

    private class Run(val exit: Int, val text: String, val result: ExecutionResult)

    fun testSynthesizesTwoModulesWithTopAndPrintsStat() {
        val dir = newTempDir()
        Files.writeString(dir.resolve("d.sv"), TWO_MODULES)
        val c = newConfiguration(dir)
        c.sourceFiles = mutableListOf("d.sv")
        c.topModule = "top"

        val run = runToCompletion(c)

        assertEquals(run.text, 0, run.exit)
        assertTrue("no stat output: ${run.text}", run.text.contains("Printing statistics") && run.text.contains("=== top ==="))
        // `synth` runs one `stat` itself; this one proves the explicit `-p stat` ran.
        assertTrue("no explicit stat command: ${run.text}", run.text.contains("Running command `stat'"))
        // Printed only when a top is set and there is more than one module: proves a top was set.
        assertTrue("no design hierarchy (top not set?): ${run.text}", run.text.contains("=== design hierarchy ==="))
        // Printed only by `-auto-top`; its absence proves `-top` (not `-auto-top`) was sent.
        // testWithoutTopUsesAutoTop asserts the positive, so this cannot become vacuously true.
        assertFalse("-auto-top was sent instead of -top: ${run.text}", run.text.contains("Automatically selected"))
    }

    fun testWithoutTopUsesAutoTop() {
        val dir = newTempDir()
        Files.writeString(dir.resolve("d.sv"), TWO_MODULES)
        val c = newConfiguration(dir)
        c.sourceFiles = mutableListOf("d.sv")

        val run = runToCompletion(c)

        assertEquals(run.text, 0, run.exit)
        assertTrue("no stat output: ${run.text}", run.text.contains("=== top ==="))
        // Without `-auto-top` (or `-top`) no top is set and this section is not printed.
        assertTrue("no design hierarchy (-auto-top not sent?): ${run.text}", run.text.contains("=== design hierarchy ==="))
        // Canary for the negative assertion above: `-auto-top` prints this when it picks the top.
        assertTrue("no auto-top selection message: ${run.text}", run.text.contains("Automatically selected"))
    }

    fun testSyntaxErrorExitsNonZeroAndErrorLineIsAClickableLink() {
        val dir = newTempDir()
        val file = dir.resolve("bad.sv")
        Files.writeString(file, "module tb;\n  this is not valid\nendmodule\n")
        val c = newConfiguration(dir)
        c.sourceFiles = mutableListOf("bad.sv")

        val run = runToCompletion(c)

        assertTrue("expected non-zero exit, output: ${run.text}", run.exit != 0)
        val errorText = run.text.lines().firstOrNull { ERROR_LINE.containsMatchIn(it) }
        assertTrue("no file:line ERROR line in: ${run.text}", errorText != null)
        val reported = ERROR_LINE.find(errorText!!)!!.groupValues[1].toInt()
        assertTrue("reported line $reported", reported in 1..3)

        // Console text and filters are asynchronous: poll (bounded) until the error line has its link.
        // The console shows extra lines (the command line), so find the line in the console's own document.
        val console = run.result.executionConsole as ConsoleViewImpl
        val hyperlinks = console.getHyperlinks()!!
        val deadline = System.currentTimeMillis() + 15_000
        var links: List<LazyFileHyperlinkInfo> = emptyList()
        var consoleText = ""
        do {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            console.flushDeferredText()
            console.waitAllRequests()
            hyperlinks.waitForPendingFilters(5_000)
            consoleText = console.editor?.document?.text ?: ""
            val index = consoleText.lines().indexOfFirst { ERROR_LINE.containsMatchIn(it) }
            links = if (index >= 0) {
                hyperlinks.findAllHyperlinksOnLine(index)
                    .mapNotNull { EditorHyperlinkSupport.getHyperlinkInfo(it) as? LazyFileHyperlinkInfo }
            } else {
                emptyList()
            }
            if (links.isEmpty()) Thread.sleep(100)
        } while (links.isEmpty() && System.currentTimeMillis() < deadline)
        assertEquals("links on the error line; console: $consoleText", 1, links.size)
        assertEquals(file.toRealPath().toString(), links[0].descriptor?.file?.toNioPath()?.toRealPath()?.toString())
        assertEquals(reported - 1, fieldValue(links[0], "documentLine"))
    }

    /** Working directory with a space; `-I` goes out relative; the header exists only under inc/ (not next to the source).
     *  `-D TOPNAME=top` names the module, so a dropped `-D` value (`module (`) fails elaboration. */
    fun testWorkingDirectoryWithSpaceRelativeIncdirIncludeAndDefine() {
        val dir = newTempDir("rtlume real yosys")
        Files.createDirectories(dir.resolve("inc"))
        Files.createDirectories(dir.resolve("src"))
        Files.writeString(dir.resolve("inc/defs.svh"), "`define BASE_BITS 3\n")
        Files.writeString(
            dir.resolve("src/top.sv"),
            """
            `include "defs.svh"
            module `TOPNAME(input [`BASE_BITS + `EXTRA_BITS - 1:0] a, output [`BASE_BITS + `EXTRA_BITS - 1:0] y);
                assign y = ~a;
            endmodule
            """.trimIndent() + "\n",
        )
        Files.writeString(dir.resolve("top.f"), "-I inc\n-D EXTRA_BITS=5\n-D TOPNAME=top\nsrc/top.sv\n")
        val c = newConfiguration(dir)
        c.filelistPath = dir.resolve("top.f").toString()
        c.topModule = "top"

        val run = runToCompletion(c)

        assertEquals(run.text, 0, run.exit)
    }

    fun testMissingTopExitsNonZero() {
        val dir = newTempDir()
        Files.writeString(dir.resolve("d.sv"), TWO_MODULES)
        val c = newConfiguration(dir)
        c.sourceFiles = mutableListOf("d.sv")
        c.topModule = "no_such_top"

        val run = runToCompletion(c)

        assertTrue("expected non-zero exit, output: ${run.text}", run.exit != 0)
        // Yosys got as far as hierarchy before failing (not a start-up failure).
        assertTrue("hierarchy did not run: ${run.text}", run.text.contains("Executing HIERARCHY pass"))
    }

    private fun newTempDir(prefix: String = "rtlume-real-yosys-test"): Path =
        Files.createTempDirectory(prefix).also { tempDirs.add(it) }

    private fun newConfiguration(workingDirectory: Path): RtlumeYosysRunConfiguration {
        val configuration = RtlumeYosysRunConfiguration(project, RtlumeYosysConfigurationType.getInstance(), "real-yosys")
        configuration.workingDirectory = workingDirectory.toString()
        return configuration
    }

    private fun fieldValue(target: Any, name: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            c.declaredFields.firstOrNull { it.name == name }?.let {
                it.isAccessible = true
                return it.get(target)
            }
            c = c.superclass
        }
        throw AssertionError("no field $name")
    }

    /** Runs [configuration] through the real profile state to completion; console text is what the process printed. */
    private fun runToCompletion(configuration: RtlumeYosysRunConfiguration): Run {
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(configuration).build()
        val state = configuration.getState(executor, environment) as RtlumeYosysRunProfileState
        val result = state.execute(executor, environment.runner)
        (result.executionConsole as? ConsoleViewImpl)?.let {
            Disposer.register(testRootDisposable, it)
            it.component // creates the editor that hosts the hyperlinks
        }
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
        return Run(exitCode.get(), text, result)
    }

    private companion object {
        /** A ceiling, not an expected time (macOS first-exec stalls). */
        const val WAIT_SECONDS = 120L

        /** `path:line: ERROR:`; the same shape in yosys 0.33 and newer. */
        val ERROR_LINE = Regex("""^.+:(\d+): ERROR:""")

        const val TWO_MODULES =
            "module sub(input a, b, output y); assign y = a & b; endmodule\n" +
                "module top(input a, b, c, output y); wire t; sub u(.a(a), .b(b), .y(t)); assign y = t | c; endmodule\n"
    }
}
