package dev.rtlume.run.verilator

import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.filters.FileHyperlinkInfo
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeSharedFakeExecutable
import dev.rtlume.settings.RtlumeSettings
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicInteger

/**
 * [RtlumeVerilatorRunProfileState.createConsole] wiring, like
 * RtlumeIverilogRunProfileStateTest: the filter must be on the console, and it
 * must get the configuration's working directory. Run tests start a fake verilator
 * (and fake simulation) child process from a shared fake executable.
 */
class RtlumeVerilatorRunProfileStateTest : RtlumePlatformTestCase() {

    private val fakeVerilator = RtlumeSharedFakeExecutable.named("fake-verilator-run")
    private val fakeSim = RtlumeSharedFakeExecutable.named("fake-verilator-sim")
    private lateinit var work: Path
    private lateinit var savedVerilatorPath: String
    private val configNames = mutableListOf<String>()
    private val strayPids = mutableListOf<Long>()
    private val consoleDirs = mutableListOf<Path>()

    override fun setUp() {
        super.setUp()
        savedVerilatorPath = RtlumeSettings.getInstance().verilatorPath
        work = Files.createTempDirectory("rtlume-vl-run-test").toRealPath()
        val unsafe = unsafeBuildPathChars(PathManager.getSystemDir().toString())
        assertTrue(
            "system dir has unsafe characters $unsafe: the product falls back to the tmpdir, this test assumes it does not",
            unsafe.isEmpty(),
        )
    }

    override fun tearDown() {
        // Every step runs even if an earlier one fails, but the first failure
        // is rethrown at the end: a cleanup failure (e.g. the fake verilatorPath
        // not restored for later test classes) must turn the test red, not be
        // swallowed. The isInitialized guards only skip steps when setUp failed
        // before assigning the field, so its own failure is not masked.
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
        if (::savedVerilatorPath.isInitialized) {
            step { RtlumeSettings.getInstance().verilatorPath = savedVerilatorPath }
        }
        step {
            strayPids.forEach { pid ->
                ProcessHandle.of(pid).ifPresent {
                    if (it.info().command().orElse("").contains("sleep")) it.destroyForcibly()
                }
            }
        }
        configNames.forEach { n -> step { deleteRecursivelyNoFollow(buildDirFor(n)) } }
        if (::work.isInitialized) step { work.toFile().deleteRecursively() }
        consoleDirs.forEach { dir ->
            step {
                if (!dir.toFile().deleteRecursively() || Files.exists(dir)) throw AssertionError("couldn't delete $dir")
            }
        }
        try {
            super.tearDown()
        } catch (t: Throwable) {
            record(t)
        }
        failure?.let { throw it }
    }

    private fun buildDirFor(name: String): Path =
        verilatorBuildDir(PathManager.getSystemDir(), project.locationHash, name)

    private fun newRunConfiguration(name: String): RtlumeVerilatorRunConfiguration {
        configNames += name
        deleteRecursivelyNoFollow(buildDirFor(name))
        val c = RtlumeVerilatorRunConfiguration(project, RtlumeVerilatorConfigurationType.getInstance(), name)
        c.workingDirectory = work.toString()
        return c
    }

    /** Fake verilator body: records argv (one per line), cwd and call count under [work], then [body]. */
    private fun installVerilator(body: String) {
        fakeVerilator.install(
            """
            echo x >> '${work.resolve("count")}'
            pwd > '${work.resolve("cwd")}'
            for a in "$@"; do printf '%s\n' "${'$'}a" >> '${work.resolve("argv")}'; done
            $body
            """.trimIndent() + "\n",
        )
        RtlumeSettings.getInstance().verilatorPath = fakeVerilator.path
    }

    private fun lines(name: String): List<String> {
        val f = work.resolve(name)
        return if (Files.exists(f)) Files.readAllLines(f) else emptyList()
    }

    private class Run(val handler: ProcessHandler, val output: StringBuilder, val exit: AtomicInteger)

    private fun start(configuration: RtlumeVerilatorRunConfiguration): Run {
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(configuration).build()
        val state = configuration.getState(executor, environment) as RtlumeVerilatorRunProfileState
        val handler = state.execute(executor, environment.runner).processHandler!!
        val output = StringBuilder()
        val exit = AtomicInteger(Int.MIN_VALUE)
        handler.addProcessListener(
            object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    synchronized(output) { output.append(event.text) }
                }

                override fun processTerminated(event: ProcessEvent) {
                    exit.set(event.exitCode)
                }
            },
        )
        handler.startNotify()
        return Run(handler, output, exit)
    }

    private fun Run.text(): String = synchronized(output) { output.toString() }

    private fun runToEnd(configuration: RtlumeVerilatorRunConfiguration): Run {
        val run = start(configuration)
        val finished = run.handler.waitFor(30_000)
        if (!finished) run.handler.destroyProcess()
        assertTrue("did not terminate in 30 s, output: ${run.text()}", finished)
        // ProcessHandler.notifyTerminated calls every processTerminated listener synchronously
        // before it releases waitFor, so the exit code and the build-dir delete are already done here.
        return run
    }

    private fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    fun testBuildArgvAndCwdInSourceFileMode() {
        val name = "d1a-argv"
        installVerilator("exit 0")
        val c = newRunConfiguration(name)
        Files.writeString(work.resolve("tb.sv"), "module tb; endmodule\n")
        c.sourceFiles = mutableListOf("tb.sv")
        runToEnd(c)
        val argv = lines("argv")
        val buildDir = buildDirFor(name)
        val i = argv.indexOf("--Mdir")
        assertTrue("no --Mdir in $argv", i >= 0)
        assertEquals(buildDir.toString(), argv[i + 1])
        assertEquals(work.toString(), lines("cwd").single())
        assertEquals("$buildDir/rtlume_linebuf.cpp", argv.last())
        assertTrue("source file missing from $argv", argv.contains(work.resolve("tb.sv").toString()))
    }

    fun testBuildFlagsFollowConfigurationOptions() {
        val name = "d1fix-flags"
        installVerilator("exit 1")
        val c = sourceConfiguration(name)
        c.topModule = "tb"
        c.warningsFatal = true
        c.traceEnabled = false
        c.extraVerilatorArgs = "-Wall -DX=1"
        runToEnd(c)
        val argv = lines("argv")
        val t = argv.indexOf("--top-module")
        assertTrue("no --top-module in $argv", t >= 0 && argv.getOrNull(t + 1) == "tb")
        assertTrue("-Wall missing from $argv", argv.contains("-Wall"))
        assertTrue("-DX=1 missing from $argv", argv.contains("-DX=1"))
        assertFalse("-Wno-fatal present in $argv", argv.contains("-Wno-fatal"))
        assertFalse("--trace present in $argv", argv.contains("--trace"))
    }

    fun testBuildFlagsDefaults() {
        val name = "d1fix-flags-default"
        installVerilator("exit 1")
        val c = sourceConfiguration(name)
        c.topModule = ""
        c.warningsFatal = false
        c.traceEnabled = true
        runToEnd(c)
        val argv = lines("argv")
        assertTrue("-Wno-fatal missing from $argv", argv.contains("-Wno-fatal"))
        assertTrue("--trace missing from $argv", argv.contains("--trace"))
        assertFalse("--top-module present in $argv", argv.contains("--top-module"))
    }

    fun testFingerprintRecordsRealPathOfSymlinkedVerilator() {
        val name = "d1fix-fingerprint"
        installVerilator("exit 1")
        val link = work.resolve("verilator-link")
        Files.createSymbolicLink(link, Path.of(fakeVerilator.path))
        RtlumeSettings.getInstance().verilatorPath = link.toString()
        runToEnd(sourceConfiguration(name))
        val fingerprint = Files.readString(buildDirFor(name).resolve(TOOLCHAIN_FINGERPRINT_NAME))
        assertTrue("fingerprint $fingerprint lacks the real path", fingerprint.contains(Path.of(fakeVerilator.path).toRealPath().toString()))
        assertFalse("fingerprint $fingerprint holds the symlink path", fingerprint.contains(link.toString()))
    }

    fun testRelativeFilelistPathResolvesAgainstWorkingDirectory() {
        val name = "d1a-filelist"
        installVerilator("exit 0")
        val c = newRunConfiguration(name)
        Files.writeString(work.resolve("top.sv"), "module top; endmodule\n")
        Files.writeString(work.resolve("files.f"), "top.sv\n")
        c.filelistPath = "files.f"
        runToEnd(c)
        assertEquals("fake verilator was not called once", 1, lines("count").size)
        val argv = lines("argv")
        assertTrue("source file missing from $argv", argv.contains(work.resolve("top.sv").toString()))
    }

    private fun staleBuildDirCase(name: String, exitCode: Int, marker: Boolean): Boolean {
        installVerilator((if (marker) "echo \"make: *** No rule to make target 'x.h'.  Stop.\" >&2\n" else "") + "exit $exitCode")
        val c = newRunConfiguration(name)
        // A sibling configuration's build directory (same project hash) must survive the delete.
        val siblingName = "$name-sibling"
        configNames += siblingName
        val sibling = buildDirFor(siblingName)
        Files.createDirectories(sibling)
        val siblingMarker = sibling.resolve("marker")
        Files.writeString(siblingMarker, "keep")
        Files.writeString(work.resolve("tb.sv"), "module tb; endmodule\n")
        c.sourceFiles = mutableListOf("tb.sv")
        runToEnd(c)
        // processTerminated listeners (the product's delete included) ran before waitFor returned.
        assertTrue("sibling build directory or its marker was deleted", Files.isDirectory(sibling) && Files.exists(siblingMarker))
        return Files.exists(buildDirFor(name))
    }

    fun testBuildDirDeletedOnExit2WithNoRuleMarker() {
        assertFalse(staleBuildDirCase("d1a-del", 2, marker = true))
    }

    fun testBuildDirKeptOnExit1WithNoRuleMarker() {
        assertTrue(staleBuildDirCase("d1a-keep1", 1, marker = true))
    }

    fun testBuildDirKeptOnExit2WithoutMarker() {
        assertTrue(staleBuildDirCase("d1a-keep2", 2, marker = false))
    }

    fun testDestroyKillsGrandchildProcess() {
        val name = "d1a-destroy"
        val pidFile = work.resolve("sleep.pid")
        installVerilator("sleep 300 &\necho \$! > '$pidFile'\nwait")
        val c = newRunConfiguration(name)
        Files.writeString(work.resolve("tb.sv"), "module tb; endmodule\n")
        c.sourceFiles = mutableListOf("tb.sv")
        val run = start(c)
        try {
            assertTrue("pidfile never appeared", waitUntil(30_000) { Files.exists(pidFile) && Files.readString(pidFile).isNotBlank() })
            val pid = Files.readString(pidFile).trim().toLong()
            strayPids += pid
            assertTrue("grandchild sleep $pid was not alive before destroyProcess()", ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
            run.handler.destroyProcess()
            val dead = waitUntil(10_000) { ProcessHandle.of(pid).map { !it.isAlive }.orElse(true) }
            assertTrue("grandchild sleep $pid survived destroyProcess()", dead)
        } finally {
            if (!run.handler.isProcessTerminated) run.handler.destroyProcess()
            run.handler.waitFor(10_000)
        }
    }

    fun testSecondStageRunsSimWithExtraArgsAndWorkingDirectory() {
        val name = "d1a-sim"
        val simDir = work.resolve("simrec")
        Files.createDirectories(simDir)
        fakeSim.install(
            """
            pwd > '${simDir.resolve("cwd")}'
            for a in "$@"; do printf '%s\n' "${'$'}a" >> '${simDir.resolve("argv")}'; done
            echo 'hello from sim'
            exit 0
            """.trimIndent() + "\n",
        )
        val c = newRunConfiguration(name)
        val buildDir = buildDirFor(name)
        // The build stage's own `--Mdir` argument names where the sim goes.
        installVerilator("while [ \"\$1\" != --Mdir ]; do shift; done; ln -s '${fakeSim.path}' \"\$2/sim\"\nexit 0")
        Files.writeString(work.resolve("tb.sv"), "module tb; endmodule\n")
        c.sourceFiles = mutableListOf("tb.sv")
        c.extraSimulationArgs = "+a +b=1"
        val run = runToEnd(c)
        assertEquals(run.text(), 0, run.exit.get())
        assertEquals(listOf("+a", "+b=1"), Files.readAllLines(simDir.resolve("argv")))
        assertEquals(work.toString(), Files.readAllLines(simDir.resolve("cwd")).single())
        assertTrue("sim output missing: ${run.text()}", run.text().contains("hello from sim"))
        assertTrue(Files.isSymbolicLink(buildDir.resolve("sim")))
    }

    private fun executeState(configuration: RtlumeVerilatorRunConfiguration): ExecutionResult {
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(configuration).build()
        val state = configuration.getState(executor, environment) as RtlumeVerilatorRunProfileState
        return state.execute(executor, environment.runner)
    }

    private fun assertExecutionFails(configuration: RtlumeVerilatorRunConfiguration): ExecutionException {
        try {
            executeState(configuration)
        } catch (e: ExecutionException) {
            return e
        }
        fail("expected an ExecutionException")
        throw AssertionError()
    }

    private fun sourceConfiguration(name: String): RtlumeVerilatorRunConfiguration {
        val c = newRunConfiguration(name)
        Files.writeString(work.resolve("tb.sv"), "module tb; endmodule\n")
        c.sourceFiles = mutableListOf("tb.sv")
        return c
    }

    fun testShimWriteFailureIsWrapped() {
        val name = "d1b-shim"
        installVerilator("exit 0")
        val c = sourceConfiguration(name)
        val buildDir = buildDirFor(name)
        Files.createDirectories(buildDir)
        // Matching fingerprint keeps the directory; a directory where the shim file belongs makes the write fail.
        Files.writeString(buildDir.resolve(TOOLCHAIN_FINGERPRINT_NAME), Path.of(fakeVerilator.path).toRealPath().toString())
        Files.createDirectory(buildDir.resolve(LINEBUF_SHIM_NAME))
        val e = assertExecutionFails(c)
        assertTrue("message: ${e.message}", e.message!!.contains("Couldn't prepare"))
    }

    fun testNonExecutableConfiguredVerilatorPathFails() {
        installVerilator("exit 0")
        val notExec = work.resolve("not-executable")
        Files.writeString(notExec, "#!/bin/sh\nexit 0\n")
        Files.setPosixFilePermissions(notExec, PosixFilePermissions.fromString("rw-r--r--"))
        RtlumeSettings.getInstance().verilatorPath = notExec.toString()
        val e = assertExecutionFails(sourceConfiguration("d1b-notexec"))
        val m = e.message!!
        assertTrue("message: $m", m.contains("Configured verilator path") && m.contains("isn't executable"))
    }

    fun testBlockingFilelistDiagnosticIsPrintedExit1AndVerilatorNotCalled() {
        installVerilator("exit 0")
        val c = newRunConfiguration("d1b-diag")
        Files.writeString(work.resolve("files.f"), "-f nested-missing.f\n")
        c.filelistPath = "files.f"
        val run = runToEnd(c)
        assertEquals(run.text(), 1, run.exit.get())
        assertTrue("diagnostic missing: ${run.text()}", run.text().contains("file not found") && run.text().contains("nested-missing.f"))
        assertTrue("fake verilator was called", lines("count").isEmpty())
    }

    fun testUnreadableFilelistFails() {
        installVerilator("exit 0")
        val c = newRunConfiguration("d1b-unreadable")
        val f = work.resolve("files.f")
        Files.writeString(f, "tb.sv\n")
        c.filelistPath = f.toString()
        val original = Files.getPosixFilePermissions(f)
        Files.setPosixFilePermissions(f, emptySet())
        try {
            val e = assertExecutionFails(c)
            assertTrue("message: ${e.message}", e.message!!.contains("Couldn't read"))
        } finally {
            Files.setPosixFilePermissions(f, original)
        }
    }

    fun testBareFileNameLinkResolvesToInputFileInSubdirectory() {
        installVerilator("echo '[0] %Warning: tb.sv:3: hello'\nexit 1")
        val c = newRunConfiguration("d1b-inputfiles")
        Files.createDirectories(work.resolve("rtl"))
        Files.writeString(work.resolve("rtl/tb.sv"), "module tb;\n\nendmodule\n")
        c.sourceFiles = mutableListOf("rtl/tb.sv")
        // Resolving the link's descriptor opens the file in the VFS; the temp dir is outside the test roots.
        VfsRootAccess.allowRootAccess(testRootDisposable, work.toString())
        val result = executeState(c)
        val console = result.executionConsole as ConsoleViewImpl
        Disposer.register(testRootDisposable, console)
        console.component
        val handler = result.processHandler
        handler.startNotify()
        assertTrue("did not terminate", handler.waitFor(30_000))
        console.flushDeferredText()
        console.waitAllRequests()
        val hyperlinks = console.getHyperlinks()!!
        hyperlinks.waitForPendingFilters(5000)
        val lineIndex = console.text.lines().indexOfFirst { it.contains("tb.sv:3") }
        assertTrue("no tb.sv:3 line in: ${console.text}", lineIndex >= 0)
        val highlighters = hyperlinks.findAllHyperlinksOnLine(lineIndex)
        assertTrue("no link on line $lineIndex of: ${console.text}", highlighters.isNotEmpty())
        val info = hyperlinks.getHyperlinkInfoByLineAndCol(lineIndex, console.text.lines()[lineIndex].indexOf("tb.sv") + 1)
        val descriptor = (info as FileHyperlinkInfo).descriptor!!
        assertEquals(work.resolve("rtl/tb.sv").toString(), descriptor.file.path)
        val document = FileDocumentManager.getInstance().getDocument(descriptor.file)!!
        val targetLine = if (descriptor.line >= 0) descriptor.line else document.getLineNumber(descriptor.offset)
        assertEquals("zero-based line of tb.sv:3", 2, targetLine)
    }

    private fun consoleFor(workingDirectory: String): ConsoleViewImpl {
        val configuration = RtlumeVerilatorRunConfiguration(project, RtlumeVerilatorConfigurationType.getInstance(), "test")
        configuration.workingDirectory = workingDirectory
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(configuration).build()
        val state = configuration.getState(executor, environment) as RtlumeVerilatorRunProfileState
        val console = createConsole(state, executor)
        Disposer.register(testRootDisposable, console)
        assertTrue("console is not a ConsoleViewImpl: ${console.javaClass}", console is ConsoleViewImpl)
        console as ConsoleViewImpl
        console.component // creates the editor that hosts the hyperlinks
        return console
    }

    private fun hasLinkOnFirstLine(console: ConsoleViewImpl, text: String): Boolean {
        console.print("$text\n", ConsoleViewContentType.ERROR_OUTPUT)
        console.flushDeferredText()
        console.waitAllRequests()
        val hyperlinks = console.getHyperlinks()!!
        hyperlinks.waitForPendingFilters(5000)
        return hyperlinks.findAllHyperlinksOnLine(0).isNotEmpty()
    }

    fun testAbsolutePathLineGetsLink() {
        val dir = newConsoleDir()
        val tb = dir.resolve("tb.sv")
        Files.writeString(tb, "module tb; endmodule\n")
        val console = consoleFor(dir.toString())
        assertTrue(
            "RtlumeVerilatorConsoleFilter is not wired into the console",
            hasLinkOnFirstLine(console, "%Error: $tb:1:1: msg"),
        )
    }

    fun testRelativePathLineUsesConfigurationWorkingDirectory() {
        val dir = newConsoleDir()
        Files.createDirectories(dir.resolve("sub"))
        Files.writeString(dir.resolve("sub/tb.sv"), "module tb; endmodule\n")
        val console = consoleFor(dir.toString())
        assertTrue(
            "filter did not get the configuration's working directory",
            hasLinkOnFirstLine(console, "%Error: sub/tb.sv:1:1: msg"),
        )
    }

    private fun newConsoleDir(): Path =
        Files.createTempDirectory("rtlume-vl-console-test").also { consoleDirs.add(it) }

    /** `createConsole` is `protected` (CommandLineState), so call it reflectively. */
    private fun createConsole(state: RtlumeVerilatorRunProfileState, executor: Executor): ConsoleView {
        val method = state.javaClass.getDeclaredMethod("createConsole", Executor::class.java)
        method.isAccessible = true
        return method.invoke(state, executor) as ConsoleView
    }
}
