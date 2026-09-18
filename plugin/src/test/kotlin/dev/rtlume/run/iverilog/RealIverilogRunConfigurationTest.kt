package dev.rtlume.run.iverilog

import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.application.PathManager
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeExecutablePathResolver
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * Drives real iverilog/vvp processes through [RtlumeIverilogRunProfileState]
 * end-to-end (PLAN.md §4 M5b spec 6): both stages into one console, stop/kill
 * semantics, and a child-process leak check. Requires iverilog and vvp on
 * PATH; fails (does not skip) if either is missing, same rule as
 * [dev.rtlume.run.filelist.RealIverilogFilelistTest].
 */
class RealIverilogRunConfigurationTest : RtlumePlatformTestCase() {

    private var preexistingChildPids: Set<Long> = emptySet()

    override fun setUp() {
        super.setUp()
        preexistingChildPids = ProcessHandle.current().descendants().map { it.pid() }.toList().toSet()
        val iverilog = RtlumeIverilogPathResolver.resolve()
        val vvp = RtlumeVvpPathResolver.resolve()
        if (iverilog !is RtlumeExecutablePathResolver.Resolution.Found) {
            fail("iverilog not found on PATH; this test must fail, not skip.")
        }
        if (vvp !is RtlumeExecutablePathResolver.Resolution.Found) {
            fail("vvp not found on PATH; this test must fail, not skip.")
        }
    }

    fun testDisplayAndFinishProducesOutputAndExitsZero() {
        val dir = newTempDir()
        Files.writeString(
            dir.resolve("tb.sv"),
            """
            module tb;
                initial begin
                    ${'$'}display("hello from rtlume");
                    ${'$'}finish;
                end
            endmodule
            """.trimIndent() + "\n",
        )
        val configuration = sourceFileConfiguration(dir, dir.resolve("tb.sv"))

        val (exitCode, output) = runToCompletion(configuration, 30)

        assertEquals("output: $output", 0, exitCode)
        assertTrue("output: $output", output.contains("hello from rtlume"))
        assertTrue("output: $output", output.contains("\$finish"))
    }

    fun testCompileErrorStopsBeforeVvpAndReportsNonZeroExit() {
        val dir = newTempDir()
        val tbFile = dir.resolve("tb.sv")
        Files.writeString(
            tbFile,
            """
            module tb;
                this is not valid verilog
            endmodule
            """.trimIndent() + "\n",
        )
        val configuration = sourceFileConfiguration(dir, tbFile)

        val (exitCode, output) = runToCompletion(configuration, 30)

        assertTrue("expected non-zero exit, output: $output", exitCode != 0)
        assertTrue("expected an error line referencing ${tbFile.fileName}, output: $output", output.contains(tbFile.fileName.toString()))
        // Not "doesn't contain \$finish" alone (PLAN.md §4 M5b 第 1 輪冷讀
        // item 3): vvp against the never-compiled out.vvp would ALSO never
        // print "$finish" - it prints "Unable to open input file" and exits
        // 255 - so that alone doesn't prove vvp was never started. This
        // does: it's vvp's own message for exactly that failure mode.
        assertFalse("vvp must not have started: $output", output.contains("Unable to open input file"))
    }

    fun testStopKeywordExitsWithoutHanging() {
        val dir = newTempDir()
        Files.writeString(
            dir.resolve("tb.sv"),
            """
            module tb;
                initial begin
                    ${'$'}display("about to stop");
                    ${'$'}stop;
                end
            endmodule
            """.trimIndent() + "\n",
        )
        val configuration = sourceFileConfiguration(dir, dir.resolve("tb.sv"))

        val (exitCode, output) = runToCompletion(configuration, 30)

        assertEquals("output: $output", 1, exitCode)
    }

    fun testStopButtonKillsRunningProcessWithNoLeftoverChildren() {
        val dir = newTempDir()
        Files.writeString(
            dir.resolve("tb.sv"),
            """
            module tb;
                initial begin
                    ${'$'}display("looping forever");
                    forever #1;
                end
            endmodule
            """.trimIndent() + "\n",
        )
        val configuration = sourceFileConfiguration(dir, dir.resolve("tb.sv"))
        val handler = executeState(configuration).processHandler!!
        handler.startNotify()

        // vvp fully buffers its stdout when it isn't a TTY (only flushed at
        // exit, which this testbench never reaches), so waiting for its
        // "looping forever" $display line to arrive would hang for the same
        // reason the leftover process itself would - poll for the real vvp
        // child process instead.
        val vvpStarted = waitUntil(15_000) {
            ProcessHandle.current().descendants().toList()
                .any { it.pid() !in preexistingChildPids && it.info().command().orElse("").endsWith("/vvp") }
        }
        assertTrue("vvp child process never appeared", vvpStarted)

        handler.destroyProcess()
        assertTrue("process did not terminate after destroyProcess()", handler.waitFor(30_000))

        val leaked = ProcessHandle.current().descendants()
            .filter { it.pid() !in preexistingChildPids }
            .filter { it.info().command().orElse("").let { c -> c.endsWith("/iverilog") || c.endsWith("/vvp") } }
            .toList()
        assertTrue("leaked child process(es): ${leaked.map { it.info().command() }}", leaked.isEmpty())
    }

    fun testForeverLoopDisplayAppearsPromptlyAndConsoleHasNoStrayArtifacts() {
        val dir = newTempDir()
        Files.writeString(
            dir.resolve("tb.sv"),
            """
            module tb;
                initial begin
                    ${'$'}display("looping forever");
                    forever #1000;
                end
            endmodule
            """.trimIndent() + "\n",
        )
        val configuration = sourceFileConfiguration(dir, dir.resolve("tb.sv"))
        val handler = executeState(configuration).processHandler!!
        val output = StringBuilder()
        handler.addProcessListener(
            object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: com.intellij.openapi.util.Key<*>) {
                    synchronized(output) { output.append(event.text) }
                }
            },
        )
        handler.startNotify()
        try {
            val appeared = waitUntil(5_000) { synchronized(output) { output.contains("looping forever") } }
            val snapshot = synchronized(output) { output.toString() }
            assertTrue("\"looping forever\" never appeared within 5s (buffered pipe not flushed): $snapshot", appeared)
            // A raw `\r` here is expected and correct, not a stray artifact: a
            // PTY's line discipline writes `\r\n`, and RtlumeIverilogRunProfileState
            // deliberately uses TerminalExecutionConsole (real terminal
            // emulation) rather than a plain console specifically because a
            // plain ConsoleView would show that `\r` verbatim instead of
            // rendering it - a plain console was not enough (PLAN.md §4 M5b
            // 第 1 輪冷讀 item 2). What must NOT show up is an ANSI escape:
            // iverilog/vvp don't emit any, so seeing one would mean this
            // handler or PtyCommandLine is somehow injecting control
            // sequences of its own.
            assertFalse(
                "stray ANSI escape in console text: ${snapshot.replace("", "\\e")}",
                snapshot.contains(""),
            )
        } finally {
            handler.destroyProcess()
            assertTrue("process did not terminate after destroyProcess()", handler.waitFor(30_000))
        }
    }

    fun testSimDirIsDeletedAfterRunCompletes() {
        val simRoot = PathManager.getSystemDir().resolve("rtlume").resolve("sim")
        val before = if (Files.isDirectory(simRoot)) Files.list(simRoot).use { it.toList() }.toSet() else emptySet()

        val dir = newTempDir()
        Files.writeString(
            dir.resolve("tb.sv"),
            """
            module tb;
                initial begin
                    ${'$'}display("hello from rtlume");
                    ${'$'}finish;
                end
            endmodule
            """.trimIndent() + "\n",
        )
        val configuration = sourceFileConfiguration(dir, dir.resolve("tb.sv"))
        val (exitCode, output) = runToCompletion(configuration, 30)
        assertEquals("output: $output", 0, exitCode)

        val after = if (Files.isDirectory(simRoot)) Files.list(simRoot).use { it.toList() }.toSet() else emptySet()
        val leftover = after - before
        assertTrue("this run's sim dir was not cleaned up: $leftover", leftover.isEmpty())
    }

    fun testSimDirIsDeletedWhenStartProcessFailsBeforeHandlerExists() {
        // buildCompileArgs() (PLAN.md §4 M5b 第 2 輪冷讀 item 1) can throw
        // ExecutionException after simDir already exists but before the
        // RtlumeIverilogProcessHandler - and its own cleanup listener - are
        // built: an unreadable filelist (chmod 0) is the only failure site
        // startProcess() has past that point (a missing filelist/file is a
        // non-throwing diagnostic instead, and resolveOrThrow() for
        // iverilog/vvp itself runs before simDir is even created, so
        // wouldn't actually exercise this fix).
        val simRoot = PathManager.getSystemDir().resolve("rtlume").resolve("sim")
        val before = if (Files.isDirectory(simRoot)) Files.list(simRoot).use { it.toList() }.toSet() else emptySet()

        val dir = newTempDir()
        val filelist = dir.resolve("build.f")
        Files.writeString(filelist, "tb.sv\n")
        Files.writeString(dir.resolve("tb.sv"), "module tb; endmodule\n")
        val originalPermissions = Files.getPosixFilePermissions(filelist)
        Files.setPosixFilePermissions(filelist, emptySet())
        try {
            val configuration = newConfiguration(dir)
            configuration.filelistPath = filelist.toString()
            try {
                executeState(configuration)
                fail("expected an ExecutionException from an unreadable filelist")
            } catch (e: com.intellij.execution.ExecutionException) {
                // expected
            }
        } finally {
            Files.setPosixFilePermissions(filelist, originalPermissions)
        }

        val after = if (Files.isDirectory(simRoot)) Files.list(simRoot).use { it.toList() }.toSet() else emptySet()
        val leftover = after - before
        assertTrue("this run's sim dir leaked after startProcess() failed early: $leftover", leftover.isEmpty())
    }

    fun testFilelistModeWithNestedIncdirAndDefineCompilesAndRuns() {
        val dir = newTempDir()
        Files.createDirectories(dir.resolve("inc"))
        Files.writeString(dir.resolve("top.f"), "-F extra.f\n-I inc\n-D GREETING_WIDTH=8\ntop.sv\n")
        Files.writeString(dir.resolve("extra.f"), "helper.sv\n")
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
        Files.writeString(dir.resolve("helper.sv"), "module helper;\nendmodule\n")

        val configuration = newConfiguration(dir)
        configuration.filelistPath = dir.resolve("top.f").toString()

        val (exitCode, output) = runToCompletion(configuration, 30)

        assertEquals("output: $output", 0, exitCode)
        assertTrue("output: $output", output.contains("top with width 8"))
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    private fun newTempDir(): Path = Files.createTempDirectory("rtlume-real-run-test")

    private fun newConfiguration(workingDirectory: Path): RtlumeIverilogRunConfiguration {
        val configuration = RtlumeIverilogRunConfiguration(project, RtlumeIverilogConfigurationType.getInstance(), "test")
        configuration.workingDirectory = workingDirectory.toString()
        return configuration
    }

    private fun sourceFileConfiguration(workingDirectory: Path, sourceFile: Path): RtlumeIverilogRunConfiguration {
        val configuration = newConfiguration(workingDirectory)
        configuration.sourceFiles = mutableListOf(sourceFile.toString())
        return configuration
    }

    private fun executeState(configuration: RtlumeIverilogRunConfiguration): com.intellij.execution.ExecutionResult {
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(configuration).build()
        val state = configuration.getState(executor, environment) as RtlumeIverilogRunProfileState
        return state.execute(executor, environment.runner)
    }

    /** Runs [configuration] to completion and returns (exit code, all console text). */
    private fun runToCompletion(configuration: RtlumeIverilogRunConfiguration, timeoutSeconds: Long): Pair<Int, String> {
        val handler = executeState(configuration).processHandler!!
        val output = StringBuilder()
        val exitCode = AtomicInteger(Int.MIN_VALUE)
        handler.addProcessListener(
            object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: com.intellij.openapi.util.Key<*>) {
                    output.append(event.text)
                }

                override fun processTerminated(event: ProcessEvent) {
                    exitCode.set(event.exitCode)
                }
            },
        )
        handler.startNotify()
        assertTrue("process did not terminate within ${timeoutSeconds}s, output so far: $output", handler.waitFor(timeoutSeconds * 1000))
        return exitCode.get() to output.toString()
    }
}
