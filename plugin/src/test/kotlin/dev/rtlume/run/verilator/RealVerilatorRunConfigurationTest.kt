package dev.rtlume.run.verilator

import com.intellij.execution.ExecutionResult
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.util.Key
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.exec.RtlumeExecutableWarmup
import dev.rtlume.exec.RtlumeSharedFakeExecutable
import dev.rtlume.lint.RtlumeVerilatorPathResolver
import dev.rtlume.settings.RtlumeSettings
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * Drives a real verilator (build) and the resulting `sim` binary through
 * [RtlumeVerilatorRunProfileState] end-to-end, the verilator counterpart of
 * RealIverilogRunConfigurationTest: both stages into one console, stop/kill
 * semantics with a process-tree leak check, pipe-not-TTY for both stages, and
 * filelist mode. Requires verilator on PATH; fails (does not skip) if it is
 * missing. No simDir tests: the verilator build directory is persistent by
 * design (PLAN.md M16).
 *
 * Every test uses its own configuration name: the build directory is keyed by
 * the name, so equal names would share (and race on) one directory.
 */
class RealVerilatorRunConfigurationTest : RtlumePlatformTestCase() {

    private var preexistingChildPids: Set<Long> = emptySet()
    private val tempDirs = mutableListOf<Path>()
    private val configNames = mutableListOf<String>()
    private var savedVerilatorPath: String? = null

    override fun setUp() {
        super.setUp()
        preexistingChildPids = ProcessHandle.current().descendants().map { it.pid() }.toList().toSet()
        savedVerilatorPath = RtlumeSettings.getInstance().verilatorPath
        RtlumeSettings.getInstance().verilatorPath = ""
        // Resolved after the override is cleared, so this checks the PATH lookup the product will use.
        val resolution = RtlumeVerilatorPathResolver.resolve()
        if (resolution !is RtlumeExecutablePathResolver.Resolution.Found) {
            fail("verilator not found on PATH (brew install verilator / apt-get install verilator); this test must fail, not skip.")
        }
        // A freshly linked executable's first exec can stall for tens of seconds on macOS.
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
        savedVerilatorPath?.let { saved -> step { RtlumeSettings.getInstance().verilatorPath = saved } }
        configNames.forEach { n ->
            step { deleteRecursivelyNoFollow(verilatorBuildDir(PathManager.getSystemDir(), project.locationHash, n)) }
        }
        tempDirs.forEach { d -> step { d.toFile().deleteRecursively() } }
        try {
            super.tearDown()
        } catch (t: Throwable) {
            record(t)
        }
        failure?.let { throw it }
    }

    fun testDisplayAndFinishProducesOutputAndExitsZero() {
        val dir = newTempDir()
        writeTb(dir, "${'$'}display(\"hello from rtlume\"); ${'$'}finish;")
        val configuration = sourceFileConfiguration("rv-hello", dir, dir.resolve("tb.sv"))

        val (exitCode, output, tagged) = runToCompletion(configuration, WAIT_SECONDS)

        assertEquals("output: $tagged", 0, exitCode)
        assertTrue("output: $tagged", output.contains("hello from rtlume"))
    }

    fun testBuildErrorStopsBeforeSimAndReportsNonZeroExit() {
        val dir = newTempDir()
        val tbFile = dir.resolve("tb.sv")
        Files.writeString(tbFile, "module tb;\n    this is not valid verilog\nendmodule\n")
        val configuration = sourceFileConfiguration("rv-builderr", dir, tbFile)

        val (exitCode, output, tagged) = runToCompletion(configuration, WAIT_SECONDS)

        assertTrue("expected non-zero exit, output: $tagged", exitCode != 0)
        assertTrue("expected an error line referencing ${tbFile.fileName}, output: $tagged", output.contains(tbFile.fileName.toString()))
        // The second stage must not have run. A parse error never creates the Mdir, so "sim does not exist"
        // is true regardless of whether stage 2 was attempted; the discriminating check is the message a
        // started-but-missing sim would produce ("Couldn't start" is the handler's own wording).
        assertFalse(
            "sim stage must not have started: $output",
            output.contains("No such file") || output.contains("Cannot run program") || output.contains("Couldn't start"),
        )
    }

    fun testStopKeywordExitsWithoutHanging() {
        val dir = newTempDir()
        writeTb(dir, "${'$'}display(\"about to stop\"); ${'$'}stop;")
        val configuration = sourceFileConfiguration("rv-stopkw", dir, dir.resolve("tb.sv"))

        val (exitCode, output, tagged) = runToCompletion(configuration, WAIT_SECONDS)

        assertTrue("output: $tagged", output.contains("about to stop"))
        // Verilator 5.052 prints "Aborting..." for $stop and exits 1; older versions may die by SIGABRT (134).
        // Only "not success" is asserted so both pass.
        assertTrue("expected non-zero exit after \$stop, output: $tagged", exitCode != 0)
    }

    /**
     * Stop while the sim (a direct JVM child) is running. This only proves the sim dies; the process-tree
     * kill is pinned by the grandchild and build-stage tests below.
     */
    fun testStopButtonKillsRunningSim() {
        val dir = newTempDir()
        writeTb(dir, "${'$'}display(\"looping forever\"); forever #1;")
        val configuration = sourceFileConfiguration("rv-stopbtn", dir, dir.resolve("tb.sv"))
        val (handler, output) = startCapturing(configuration)
        val recorded = mutableListOf<ProcessHandle>()
        try {
            // Wait for the second stage (sim) to be running: its first line proves the build is done.
            val simRunning = waitUntil(WAIT_SECONDS * 1000) { synchronized(output) { output.contains("looping forever") } }
            assertTrue("sim never printed its first line: ${synchronized(output) { output.toString() }}", simRunning)

            val before = ProcessHandle.current().descendants().toList().filter { it.pid() !in preexistingChildPids }
            recorded += before
            assertTrue("sim process not seen among descendants: ${before.map { it.info().command() }}",
                before.any { it.info().command().orElse("").endsWith("/sim") })

            handler.destroyProcess()
            val terminated = handler.waitFor(30_000)

            val survivors = survivorsOf(recorded)
            // Name-based check on what is still below us, for processes started after the snapshot.
            ProcessHandle.current().descendants()
                .filter { it.pid() !in preexistingChildPids }
                .filter { h ->
                    val cmd = h.info().command().orElse("")
                    val base = cmd.substringAfterLast('/')
                    base in LEAK_NAMES ||
                        (base.startsWith("perl") && h.info().arguments().orElse(emptyArray()).any { it.contains("verilator") })
                }
                .forEach { survivors += "${it.pid()} ${it.info().command().orElse("?")}" }

            assertTrue("process did not terminate after destroyProcess()", terminated)
            assertTrue("leaked process(es) after stop: $survivors", survivors.isEmpty())
        } finally {
            cleanupStop(handler, recorded)
        }
    }

    /** Stop while the testbench's `$system("sleep 90")` grandchild runs: the whole tree under sim must die. */
    fun testStopButtonKillsSimGrandchild() {
        val dir = newTempDir()
        writeTb(dir, "${'$'}display(\"sleeping\"); ${'$'}system(\"sleep 90\"); ${'$'}finish;")
        val configuration = sourceFileConfiguration("rv-stopgc", dir, dir.resolve("tb.sv"))
        val (handler, output) = startCapturing(configuration)
        val recorded = mutableListOf<ProcessHandle>()
        try {
            val printed = waitUntil(WAIT_SECONDS * 1000) { synchronized(output) { output.contains("sleeping") } }
            assertTrue("sim never printed its first line: ${synchronized(output) { output.toString() }}", printed)
            // Recorded BEFORE stop: a reparented grandchild no longer shows under descendants() afterwards.
            val sleepSeen = waitUntil(20_000) {
                val d = ProcessHandle.current().descendants().toList().filter { it.pid() !in preexistingChildPids }
                if (d.any { it.info().command().orElse("").substringAfterLast('/') == "sleep" }) {
                    recorded += d
                    true
                } else {
                    false
                }
            }
            assertTrue("the sleep grandchild never appeared among descendants", sleepSeen)

            handler.destroyProcess()
            val terminated = handler.waitFor(30_000)
            waitUntil(10_000) { survivorsOf(recorded).isEmpty() }
            val survivors = survivorsOf(recorded)

            assertTrue("process did not terminate after destroyProcess()", terminated)
            assertTrue("leaked process(es) after stop: $survivors", survivors.isEmpty())
        } finally {
            cleanupStop(handler, recorded)
        }
    }

    /**
     * Stop while the build stage is running (make/compiler children). Killing only the direct child would
     * leave an orphaned chain that finishes within seconds and links `sim`, so after the pids are dead the
     * test waits [ORPHAN_GRACE_MS] and asserts that no sim binary appeared.
     */
    fun testStopDuringBuildKillsBuildTreeAndNoSimIsLinked() {
        val dir = newTempDir()
        writeTb(dir, "${'$'}display(\"never reached\"); ${'$'}finish;")
        val configuration = sourceFileConfiguration("rv-stopbuild", dir, dir.resolve("tb.sv"))
        val (handler, output) = startCapturing(configuration)
        val recorded = mutableListOf<ProcessHandle>()
        try {
            var seen = ""
            val found = waitUntil(WAIT_SECONDS * 1000, intervalMs = 20) {
                if (handler.isProcessTerminated) return@waitUntil true
                val d = ProcessHandle.current().descendants().toList().filter { it.pid() !in preexistingChildPids }
                val hit = d.firstOrNull { it.info().command().orElse("").substringAfterLast('/') in BUILD_TOOLS }
                if (hit != null) {
                    recorded += d
                    seen = d.joinToString { it.info().command().orElse("?").substringAfterLast('/') }
                    true
                } else {
                    false
                }
            }
            assertTrue(
                "no build tool process ($BUILD_TOOLS) was observed before the build ended " +
                    "(found=$found, terminated=${handler.isProcessTerminated}); this test cannot pass silently. " +
                    "output: ${synchronized(output) { output.toString() }}",
                recorded.isNotEmpty(),
            )
            // The product falls back to a tmpdir build dir when the system dir has unsafe characters; the
            // sim check below would then look in the wrong place and pass vacuously.
            val sim = verilatorBuildDir(PathManager.getSystemDir(), project.locationHash, configuration.name).resolve("sim")
            assertTrue("build dir ${sim.parent} does not exist while the build runs", Files.isDirectory(sim.parent))

            handler.destroyProcess()
            val terminated = handler.waitFor(30_000)
            waitUntil(30_000) { survivorsOf(recorded).isEmpty() }
            // Let an orphaned (not killed) build chain run to completion and link sim, if it were alive.
            Thread.sleep(ORPHAN_GRACE_MS)
            val survivors = survivorsOf(recorded)

            assertTrue("process did not terminate after destroyProcess()", terminated)
            assertTrue("leaked process(es) after stop during build (seen: $seen): $survivors", survivors.isEmpty())
            assertFalse("an orphaned build finished and linked $sim", Files.exists(sim))
        } finally {
            cleanupStop(handler, recorded)
        }
    }

    private fun startCapturing(configuration: RtlumeVerilatorRunConfiguration): Pair<ProcessHandler, StringBuilder> {
        val handler = executeState(configuration).processHandler!!
        val output = StringBuilder()
        handler.addProcessListener(
            object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    synchronized(output) { output.append(event.text) }
                }
            },
        )
        handler.startNotify()
        return handler to output
    }

    // Handles, not pids: isAlive also compares the start time, so a reused pid does not count as a survivor.
    private fun survivorsOf(handles: List<ProcessHandle>): MutableList<String> =
        handles.filter { it.isAlive }
            .mapTo(mutableListOf()) { "${it.pid()} ${it.info().commandLine().orElse(it.info().command().orElse("?"))}" }

    /** Runs even when an earlier assertion failed: no sim (or its children) may outlive the test. */
    private fun cleanupStop(handler: ProcessHandler, recorded: List<ProcessHandle>) {
        if (!handler.isProcessTerminated) {
            handler.destroyProcess()
            handler.waitFor(30_000)
        }
        recorded.forEach { if (it.isAlive) it.destroyForcibly() }
    }

    fun testSimLineReachesConsoleWhileSimStillRunsAndConsoleHasNoStrayArtifacts() {
        val dir = newTempDir()
        writeTb(dir, "${'$'}display(\"looping forever\"); forever #1000;")
        val configuration = sourceFileConfiguration("rv-prompt", dir, dir.resolve("tb.sv"))
        val handler = executeState(configuration).processHandler!!
        val output = StringBuilder()
        handler.addProcessListener(
            object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    synchronized(output) { output.append(event.text) }
                }
            },
        )
        handler.startNotify()
        try {
            // Only the line-buffering shim is guarded, not timing: the line must reach the console while the
            // simulation is still running forever (it never exits on its own), so a block-buffered pipe fails.
            val appeared = waitUntil(WAIT_SECONDS * 1000) { synchronized(output) { output.contains("looping forever") } }
            val snapshot = synchronized(output) { output.toString() }
            assertTrue("\"looping forever\" never appeared (buffered pipe not flushed?): $snapshot", appeared)
            assertFalse("sim ended on its own: process terminated", handler.isProcessTerminated)
            assertFalse("stray \\r in console text: ${snapshot.replace("\r", "\\r")}", snapshot.contains("\r"))
            assertFalse("stray ANSI escape in console text: ${snapshot.replace("\u001b", "\\e")}", snapshot.contains("\u001b"))
        } finally {
            handler.destroyProcess()
            assertTrue("process did not terminate after destroyProcess()", handler.waitFor(30_000))
        }
    }

    /**
     * Guards against a PTY being put back under verilator: a wrapper script configured as the verilator
     * path reports whether its stdout is a TTY, then execs the real verilator.
     */
    fun testVerilatorStdoutIsPipeNotTty() {
        val dir = newTempDir()
        writeTb(dir, "${'$'}display(\"hello\"); ${'$'}finish;")
        val realVerilator =
            (RtlumeVerilatorPathResolver.resolve() as RtlumeExecutablePathResolver.Resolution.Found).path
        val wrapper = RtlumeSharedFakeExecutable.named("verilator-wrapper")
        wrapper.install("if [ -t 1 ]; then echo STDOUT_IS_TTY; else echo STDOUT_IS_PIPE; fi\nexec \"$realVerilator\" \"\$@\"\n")
        RtlumeSettings.getInstance().verilatorPath = wrapper.path

        val configuration = sourceFileConfiguration("rv-pipe-verilator", dir, dir.resolve("tb.sv"))
        val (exitCode, output, tagged) = runToCompletion(configuration, WAIT_SECONDS)

        assertEquals("output: $tagged", 0, exitCode)
        assertTrue("verilator stdout should be a pipe, output: $tagged", output.contains("STDOUT_IS_PIPE"))
        assertFalse("verilator stdout is a TTY (PTY put back?), output: $tagged", output.contains("STDOUT_IS_TTY"))
    }

    /** Same guard for the sim stage: the testbench's `$system` child inherits the sim's stdout. */
    fun testSimStdoutIsPipeNotTty() {
        val dir = newTempDir()
        writeTb(
            dir,
            "${'$'}system(\"if [ -t 1 ]; then echo STDOUT_IS_TTY; else echo STDOUT_IS_PIPE; fi\"); ${'$'}finish;",
        )
        val configuration = sourceFileConfiguration("rv-pipe-sim", dir, dir.resolve("tb.sv"))

        val (exitCode, output, tagged) = runToCompletion(configuration, WAIT_SECONDS)

        assertEquals("output: $tagged", 0, exitCode)
        assertTrue("sim stdout should be a pipe, output: $tagged", output.contains("STDOUT_IS_PIPE"))
        assertFalse("sim stdout is a TTY (PTY put back?), output: $tagged", output.contains("STDOUT_IS_TTY"))
    }

    fun testStdinIsNotClosedSoTestbenchCanReadTypedInput() {
        val dir = newTempDir()
        Files.writeString(
            dir.resolve("tb.sv"),
            """
            module tb;
                integer c;
                initial begin
                    c = ${'$'}fgetc(32'h8000_0000);
                    ${'$'}display("got char %c", c);
                    ${'$'}finish;
                end
            endmodule
            """.trimIndent() + "\n",
        )
        val configuration = sourceFileConfiguration("rv-stdin", dir, dir.resolve("tb.sv"))
        val handler = executeState(configuration).processHandler!!
        val output = StringBuilder()
        handler.addProcessListener(
            object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    synchronized(output) { output.append("[$outputType]").append(event.text) }
                }
            },
        )
        handler.startNotify()
        // processInput is the current stage's: during the build stage a write is discarded, so keep
        // writing until sim (the stage that reads it) has consumed one and exited.
        val deadline = System.currentTimeMillis() + WAIT_SECONDS * 1000
        while (!handler.isProcessTerminated && System.currentTimeMillis() < deadline) {
            try {
                handler.processInput?.let {
                    it.write("x\n".toByteArray())
                    it.flush()
                }
            } catch (_: java.io.IOException) {
                // that stage just exited; the next one is picked up next round
            }
            handler.waitFor(200)
        }
        val finished = handler.waitFor(30_000)
        if (!finished) {
            handler.destroyProcess()
            handler.waitFor(10_000)
        }
        val snapshot = synchronized(output) { output.toString() }
        assertTrue("did not exit after typed input, output: $snapshot", finished)
        assertTrue("typed char missing, output: $snapshot", snapshot.contains("got char x"))
    }

    fun testFilelistModeWithNestedIncdirAndDefineBuildsAndRuns() {
        val dir = newTempDir()
        Files.createDirectories(dir.resolve("inc"))
        Files.createDirectories(dir.resolve("sub"))
        // helper.sv lives under sub/ and is named relative to the nested .f, so an unprocessed -F is MODMISSING.
        Files.writeString(dir.resolve("top.f"), "-F sub/extra.f\n-I inc\n-D GREETING_WIDTH=8\ntop.sv\n")
        Files.writeString(dir.resolve("sub/extra.f"), "helper.sv\n")
        Files.writeString(dir.resolve("inc/incfile.vh"), "// present so -I can find it\n")
        Files.writeString(
            dir.resolve("top.sv"),
            """
            `include "incfile.vh"
            module top;
                parameter WIDTH_P = `GREETING_WIDTH;
                initial begin
                    ${'$'}display("top with width %0d", WIDTH_P);
                    ${'$'}finish;
                end
                helper h();
            endmodule
            """.trimIndent() + "\n",
        )
        Files.writeString(dir.resolve("sub/helper.sv"), "module helper;\nendmodule\n")

        val configuration = newConfiguration("rv-filelist", dir)
        configuration.filelistPath = dir.resolve("top.f").toString()

        val (exitCode, output, tagged) = runToCompletion(configuration, WAIT_SECONDS)

        assertEquals("output: $tagged", 0, exitCode)
        assertTrue("output: $tagged", output.contains("top with width 8"))
    }

    private fun writeTb(dir: Path, body: String) {
        Files.writeString(dir.resolve("tb.sv"), "module tb;\n    initial begin\n        $body\n    end\nendmodule\n")
    }

    private fun waitUntil(timeoutMs: Long, intervalMs: Long = 50, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(intervalMs)
        }
        return condition()
    }

    private fun newTempDir(): Path = Files.createTempDirectory("rtlume-real-vl-run-test").toRealPath().also { tempDirs.add(it) }

    private fun newConfiguration(name: String, workingDirectory: Path): RtlumeVerilatorRunConfiguration {
        configNames += name
        deleteRecursivelyNoFollow(verilatorBuildDir(PathManager.getSystemDir(), project.locationHash, name))
        val configuration = RtlumeVerilatorRunConfiguration(project, RtlumeVerilatorConfigurationType.getInstance(), name)
        configuration.workingDirectory = workingDirectory.toString()
        return configuration
    }

    private fun sourceFileConfiguration(name: String, workingDirectory: Path, sourceFile: Path): RtlumeVerilatorRunConfiguration {
        val configuration = newConfiguration(name, workingDirectory)
        configuration.sourceFiles = mutableListOf(sourceFile.toString())
        return configuration
    }

    private fun executeState(configuration: RtlumeVerilatorRunConfiguration): ExecutionResult {
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(configuration).build()
        val state = configuration.getState(executor, environment) as RtlumeVerilatorRunProfileState
        return state.execute(executor, environment.runner)
    }

    /** Runs [configuration] to completion and returns (exit code, all console text, the same text with each chunk prefixed by its output type). */
    private fun runToCompletion(configuration: RtlumeVerilatorRunConfiguration, timeoutSeconds: Long): Triple<Int, String, String> {
        val handler = executeState(configuration).processHandler!!
        val output = StringBuilder()
        val tagged = StringBuilder()
        val exitCode = AtomicInteger(Int.MIN_VALUE)
        handler.addProcessListener(
            object : ProcessListener {
                // stdout and stderr readers run in parallel.
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    synchronized(output) {
                        output.append(event.text)
                        tagged.append("[$outputType]").append(event.text)
                    }
                }

                override fun processTerminated(event: ProcessEvent) {
                    exitCode.set(event.exitCode)
                }
            },
        )
        handler.startNotify()
        val finished = handler.waitFor(timeoutSeconds * 1000)
        if (!finished) {
            handler.destroyProcess()
            handler.waitFor(10_000)
        }
        val taggedSnapshot = synchronized(output) { tagged.toString() }
        assertTrue("process did not terminate within ${timeoutSeconds}s, output so far: $taggedSnapshot", finished)
        return Triple(exitCode.get(), synchronized(output) { output.toString() }, taggedSnapshot)
    }

    private companion object {
        /** Cold C++ builds and macOS first-exec stalls are slow; this is a ceiling, not an expected time. */
        const val WAIT_SECONDS = 180L

        /** Build-stage tools (make is `gnumake` on macOS; ccache may front the compiler on Linux). */
        val BUILD_TOOLS = setOf("verilator_bin", "make", "gnumake", "ccache", "c++", "clang", "clang++", "g++", "cc1plus")

        /** Names that must not survive a stop: the build tools plus the sim itself. */
        val LEAK_NAMES = BUILD_TOOLS + "sim"

        /** How long to let a not-killed build chain run on after a stop (see the build-stage test). */
        const val ORPHAN_GRACE_MS = 20_000L
    }
}
