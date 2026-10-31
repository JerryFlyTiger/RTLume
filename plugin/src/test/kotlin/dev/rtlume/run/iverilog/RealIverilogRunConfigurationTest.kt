package dev.rtlume.run.iverilog

import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.application.PathManager
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.exec.RtlumeSharedFakeExecutable
import dev.rtlume.settings.RtlumeSettings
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
    private val tempDirs = mutableListOf<Path>()

    override fun tearDown() {
        var failure: Throwable? = null
        try {
            for (dir in tempDirs) {
                if (!dir.toFile().deleteRecursively() || Files.exists(dir)) {
                    failure = AssertionError("couldn't delete $dir")
                }
            }
        } finally {
            try {
                super.tearDown()
            } catch (t: Throwable) {
                failure?.addSuppressed(t) ?: run { failure = t }
            }
        }
        failure?.let { throw it }
    }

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

        val (exitCode, output, tagged) = runToCompletion(configuration, 30)

        assertEquals("output: $tagged", 0, exitCode)
        assertTrue("output: $tagged", output.contains("hello from rtlume"))
        assertTrue("output: $tagged", output.contains("\$finish"))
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

        val (exitCode, output, tagged) = runToCompletion(configuration, 30)

        assertTrue("expected non-zero exit, output: $tagged", exitCode != 0)
        assertTrue("expected an error line referencing ${tbFile.fileName}, output: $tagged", output.contains(tbFile.fileName.toString()))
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

        val (exitCode, _, tagged) = runToCompletion(configuration, 30)

        assertEquals("output: $tagged", 1, exitCode)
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

        // Polling for the real vvp child process, not for its "looping
        // forever" $display line: this test is about the process tree, so it
        // should not also depend on output arriving (vvp runs with `-i`, so
        // the line would arrive, but that is covered by the test below).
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
            // This only guards the handler injecting `\r` itself: the reader
            // splits lines and turns `\r\n` into `\n`, so putting a PTY back
            // would not fail this assertion (testVvpStdoutIsPipeNotTty guards
            // that). ANSI escapes are not emitted by iverilog/vvp either.
            assertFalse("stray \\r in console text: ${snapshot.replace("\r", "\\r")}", snapshot.contains("\r"))
            assertFalse(
                "stray ANSI escape in console text: ${snapshot.replace("", "\\e")}",
                snapshot.contains(""),
            )
        } finally {
            handler.destroyProcess()
            assertTrue("process did not terminate after destroyProcess()", handler.waitFor(30_000))
        }
    }

    /**
     * Guards against a PTY being put back under vvp (the iverilog stage has
     * its own guard, [testIverilogStdoutIsPipeNotTty]). Not done from inside
     * the testbench: iverilog compiles `$system` without an error, but vvp
     * then reports `System task/function $system() is not defined by any
     * module` when it loads and the program will not run. So a small wrapper
     * script is configured as the vvp path instead. It reports whether its
     * own stdout (the one the handler gave it) is a TTY, then execs the real
     * vvp.
     */
    fun testVvpStdoutIsPipeNotTty() {
        val dir = newTempDir()
        writeHelloTb(dir)
        val realVvp = (RtlumeVvpPathResolver.resolve() as RtlumeExecutablePathResolver.Resolution.Found).path
        assertWrapperSeesPipe(dir, "vvp", realVvp, { it.vvpPath }, { s, v -> s.vvpPath = v })
    }

    /**
     * Guards against a PTY being put back under iverilog (the vvp stage has
     * its own guard, [testVvpStdoutIsPipeNotTty]). The root cause may involve
     * the iverilog stage's pty4j Reaper writing into the vvp selfpipe, so
     * both stages need a guard. The wrapper prints its marker
     * unconditionally, since iverilog itself prints nothing when compilation
     * succeeds.
     */
    fun testIverilogStdoutIsPipeNotTty() {
        val dir = newTempDir()
        writeHelloTb(dir)
        // Resolve the real path before the setting is swapped.
        val realIverilog =
            (RtlumeIverilogPathResolver.resolve() as RtlumeExecutablePathResolver.Resolution.Found).path
        assertWrapperSeesPipe(dir, "iverilog", realIverilog, { it.iverilogPath }, { s, v -> s.iverilogPath = v })
    }

    private fun writeHelloTb(dir: Path) {
        Files.writeString(
            dir.resolve("tb.sv"),
            """
            module tb;
                initial begin
                    ${'$'}display("hello");
                    ${'$'}finish;
                end
            endmodule
            """.trimIndent() + "\n",
        )
    }

    /**
     * Points one executable setting at a wrapper script that prints
     * STDOUT_IS_TTY / STDOUT_IS_PIPE and then execs [realPath], runs the
     * tb.sv in [dir], and asserts the wrapper saw a pipe. The setting is
     * restored in the finally block here, not in any caller-supplied code.
     */
    private fun assertWrapperSeesPipe(
        dir: Path,
        name: String,
        realPath: String,
        getPath: (RtlumeSettings) -> String,
        setPath: (RtlumeSettings, String) -> Unit,
    ) {
        // The shared, already-warmed wrapper (a fresh script's first exec can queue behind macOS's scan for a long
        // time); only its body is rewritten. The body is sourced by the script's own shell, so `[ -t 1 ]` sees the same stdout.
        val wrapper = RtlumeSharedFakeExecutable.named("$name-wrapper")
        wrapper.install("if [ -t 1 ]; then echo STDOUT_IS_TTY; else echo STDOUT_IS_PIPE; fi\nexec \"$realPath\" \"\$@\"\n")
        val settings = RtlumeSettings.getInstance()
        val originalPath = getPath(settings)
        setPath(settings, wrapper.path)
        try {
            val configuration = sourceFileConfiguration(dir, dir.resolve("tb.sv"))

            val (exitCode, output, tagged) = runToCompletion(configuration, 30)

            assertEquals("output: $tagged", 0, exitCode)
            assertTrue("$name stdout should be a pipe, output: $tagged", output.contains("STDOUT_IS_PIPE"))
            assertFalse("$name stdout is a TTY (PTY put back?), output: $tagged", output.contains("STDOUT_IS_TTY"))
        } finally {
            setPath(settings, originalPath)
        }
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
        val configuration = sourceFileConfiguration(dir, dir.resolve("tb.sv"))
        val handler = executeState(configuration).processHandler!!
        val output = StringBuilder()
        handler.addProcessListener(
            object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: com.intellij.openapi.util.Key<*>) {
                    synchronized(output) { output.append("[$outputType]").append(event.text) }
                }
            },
        )
        handler.startNotify()
        // processInput is the current stage's: during the iverilog stage a
        // write goes to iverilog and is simply discarded, so keep writing
        // until vvp (the stage that reads it) has consumed one and exited.
        val deadline = System.currentTimeMillis() + 30_000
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
        val (exitCode, _, tagged) = runToCompletion(configuration, 30)
        assertEquals("output: $tagged", 0, exitCode)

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

        val (exitCode, output, tagged) = runToCompletion(configuration, 30)

        assertEquals("output: $tagged", 0, exitCode)
        assertTrue("output: $tagged", output.contains("top with width 8"))
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    private fun newTempDir(): Path = Files.createTempDirectory("rtlume-real-run-test").also { tempDirs.add(it) }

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

    /** Runs [configuration] to completion and returns (exit code, all console text, the same text with each chunk prefixed by its output type). */
    private fun runToCompletion(configuration: RtlumeIverilogRunConfiguration, timeoutSeconds: Long): Triple<Int, String, String> {
        val handler = executeState(configuration).processHandler!!
        val output = StringBuilder()
        val tagged = StringBuilder()
        val exitCode = AtomicInteger(Int.MIN_VALUE)
        handler.addProcessListener(
            object : ProcessListener {
                // stdout and stderr readers run in parallel.
                override fun onTextAvailable(event: ProcessEvent, outputType: com.intellij.openapi.util.Key<*>) {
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
}
