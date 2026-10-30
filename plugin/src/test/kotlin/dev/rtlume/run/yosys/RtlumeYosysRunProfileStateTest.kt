package dev.rtlume.run.yosys

import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeSharedFakeExecutable
import dev.rtlume.run.filelist.Filelist
import dev.rtlume.settings.RtlumeSettings
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * [RtlumeYosysRunProfileState]: argv and cwd of the yosys child process (a fake
 * from a shared fake executable), the scope note, and the not-started paths.
 */
class RtlumeYosysRunProfileStateTest : RtlumePlatformTestCase() {

    private val fakeYosys = RtlumeSharedFakeExecutable.named("fake-yosys-run")
    private lateinit var work: Path
    private lateinit var savedYosysPath: String

    override fun setUp() {
        super.setUp()
        savedYosysPath = RtlumeSettings.getInstance().yosysPath
        work = Files.createTempDirectory("rtlume-yosys-run-test").toRealPath()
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
        if (::savedYosysPath.isInitialized) step { RtlumeSettings.getInstance().yosysPath = savedYosysPath }
        if (::work.isInitialized) step { check(work.toFile().deleteRecursively()) { "couldn't delete $work" } }
        try {
            super.tearDown()
        } catch (t: Throwable) {
            failure?.addSuppressed(t) ?: run { failure = t }
        }
        failure?.let { throw it }
    }

    private fun installYosys(body: String = "exit 0") {
        fakeYosys.install(
            """
            echo x >> '${work.resolve("count")}'
            pwd > '${work.resolve("cwd")}'
            for a in "$@"; do printf '%s\n' "${'$'}a" >> '${work.resolve("argv")}'; done
            $body
            """.trimIndent() + "\n",
        )
        RtlumeSettings.getInstance().yosysPath = fakeYosys.path
    }

    private fun lines(name: String): List<String> {
        val f = work.resolve(name)
        return if (Files.exists(f)) Files.readAllLines(f) else emptyList()
    }

    private fun newConfiguration(): RtlumeYosysRunConfiguration {
        val c = RtlumeYosysRunConfiguration(project, RtlumeYosysConfigurationType.getInstance(), "yosys-test")
        c.workingDirectory = work.toString()
        return c
    }

    private fun sourceConfiguration(): RtlumeYosysRunConfiguration {
        val c = newConfiguration()
        Files.writeString(work.resolve("a.sv"), "module a; endmodule\n")
        c.sourceFiles = mutableListOf("a.sv")
        return c
    }

    private fun execute(configuration: RtlumeYosysRunConfiguration): ExecutionResult {
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(configuration).build()
        val state = configuration.getState(executor, environment) as RtlumeYosysRunProfileState
        return state.execute(executor, environment.runner)
    }

    private class Run(val handler: ProcessHandler, val output: StringBuilder, val exit: AtomicInteger) {
        fun text(): String = synchronized(output) { output.toString() }
    }

    private fun runToEnd(configuration: RtlumeYosysRunConfiguration): Run {
        val handler = execute(configuration).processHandler!!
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
        val run = Run(handler, output, exit)
        val finished = handler.waitFor(30_000)
        if (!finished) handler.destroyProcess()
        assertTrue("did not terminate in 30 s, output: ${run.text()}", finished)
        return run
    }

    private fun assertExecutionFails(configuration: RtlumeYosysRunConfiguration): ExecutionException {
        try {
            execute(configuration)
        } catch (e: ExecutionException) {
            return e
        }
        fail("expected an ExecutionException")
        throw AssertionError()
    }

    fun testGetStateIsProfileState() {
        val c = sourceConfiguration()
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(c).build()
        val state = c.getState(executor, environment)
        assertTrue("state: $state", state is RtlumeYosysRunProfileState)
    }

    fun testArgvCwdAndScopeNote() {
        installYosys("echo from-yosys")
        val c = sourceConfiguration()
        c.topModule = "a"
        val run = runToEnd(c)
        assertEquals(run.text(), 0, run.exit.get())
        val expected = yosysInvocation(
            Filelist(listOf(work.resolve("a.sv").toString()), emptyList(), emptyMap(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList()),
            "a",
            work,
        ) { it.toRealPath() }
        assertEquals(expected.args, lines("argv"))
        assertEquals(work.toString(), lines("cwd").single())
        assertEquals(RtlumeYosysRunProfileState.SCOPE_NOTE, run.text().lines().first())
        assertEquals(
            "Note: yosys's built-in SystemVerilog frontend covers a subset. Classes, package imports inside modules and concurrent assertions other than a plain assert property (expr) fail to parse; interface/modport ports synthesize wrong with only a warning.",
            run.text().lines().first(),
        )
        assertTrue(run.text(), run.text().contains("from-yosys"))
    }

    fun testIncdirUnderSpacedWorkingDirectoryIsRelativeAndCwdMatches() {
        installYosys()
        val spaced = work.resolve("sp ace")
        Files.createDirectories(spaced.resolve("inc"))
        Files.writeString(spaced.resolve("a.sv"), "module a; endmodule\n")
        Files.writeString(spaced.resolve("files.f"), "+incdir+inc\na.sv\n")
        val c = newConfiguration()
        c.workingDirectory = spaced.toString()
        c.filelistPath = "files.f"
        val run = runToEnd(c)
        assertEquals(run.text(), 0, run.exit.get())
        val read = lines("argv").first { it.startsWith("read_verilog") }
        assertTrue(read, read.startsWith("read_verilog -sv -Iinc "))
        assertEquals(spaced.toString(), lines("cwd").single())
    }

    fun testInvocationErrorsPreventRunAndExit1() {
        installYosys()
        val c = newConfiguration()
        Files.writeString(work.resolve("b\\s.sv"), "module b; endmodule\n")
        c.sourceFiles = mutableListOf("b\\s.sv")
        val run = runToEnd(c)
        assertEquals(run.text(), 1, run.exit.get())
        assertTrue(run.text(), run.text().contains("cannot be passed to yosys"))
        assertEquals(RtlumeYosysRunProfileState.SCOPE_NOTE, run.text().lines().first())
        assertTrue("fake yosys was called", lines("count").isEmpty())
    }

    fun testFilelistDiagnosticPreventsRunAndExit1() {
        installYosys()
        Files.writeString(work.resolve("files.f"), "a.sv\n-f nested-missing.f\n")
        Files.writeString(work.resolve("a.sv"), "module a; endmodule\n")
        val c = newConfiguration()
        c.filelistPath = "files.f"
        val run = runToEnd(c)
        assertEquals(run.text(), 1, run.exit.get())
        assertTrue(run.text(), run.text().contains("nested-missing.f"))
        assertTrue("fake yosys was called", lines("count").isEmpty())
    }

    fun testUnreadableFilelistFails() {
        installYosys()
        val f = work.resolve("files.f")
        Files.writeString(f, "a.sv\n")
        val c = newConfiguration()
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

    fun testNotesFollowScopeNoteOnSuccess() {
        installYosys()
        Files.writeString(work.resolve("a.sv"), "module a; endmodule\n")
        Files.writeString(work.resolve("files.f"), "-y libdir\na.sv\n")
        val c = newConfiguration()
        c.filelistPath = "files.f"
        val run = runToEnd(c)
        assertEquals(run.text(), 0, run.exit.get())
        val l = run.text().lines()
        assertEquals(RtlumeYosysRunProfileState.SCOPE_NOTE, l[0])
        assertTrue(run.text(), l[1].startsWith("Ignored library directories"))
    }

    fun testNotesThenErrorsOrder() {
        installYosys()
        Files.writeString(work.resolve("b\\s.sv"), "module b; endmodule\n")
        Files.writeString(work.resolve("files.f"), "-y libdir\n\"b\\s.sv\"\n")
        val c = newConfiguration()
        c.filelistPath = "files.f"
        val run = runToEnd(c)
        assertEquals(run.text(), 1, run.exit.get())
        val l = run.text().lines()
        assertEquals(RtlumeYosysRunProfileState.SCOPE_NOTE, l[0])
        assertTrue(run.text(), l[1].startsWith("Ignored library directories"))
        assertTrue(run.text(), l[2].contains("cannot be passed"))
        assertTrue("fake yosys was called", lines("count").isEmpty())
    }

    fun testIncdirReachedThroughSymlinkedWorkingDirectoryUsesRealPath() {
        installYosys()
        val real = work.resolve("sp ace")
        Files.createDirectories(real.resolve("inc"))
        Files.writeString(real.resolve("a.sv"), "module a; endmodule\n")
        // The absolute incdir is spelled with the physical path; the working directory is a symlink to it.
        Files.writeString(real.resolve("files.f"), "\"+incdir+${real.resolve("inc")}\"\na.sv\n")
        val link = work.resolve("lnk")
        Files.createSymbolicLink(link, real)
        val c = newConfiguration()
        c.workingDirectory = link.toString()
        c.filelistPath = "files.f"
        val run = runToEnd(c)
        assertEquals(run.text(), 0, run.exit.get())
        val read = lines("argv").first { it.startsWith("read_verilog") }
        assertTrue(read, read.startsWith("read_verilog -sv -Iinc "))
        assertEquals(link.toString(), lines("cwd").single()) // logical path: GeneralCommandLine sets PWD
    }

    fun testRelativeWorkingDirectoryGivesAbsoluteSourcePathsAndRightCwd() {
        installYosys()
        Files.writeString(work.resolve("a.sv"), "module a; endmodule\n")
        // Relative to the JVM cwd, without creating anything there: ../.. up to the temp dir.
        val relative = Path.of("").toAbsolutePath().relativize(work)
        assertFalse(relative.toString(), relative.isAbsolute)
        val c = RtlumeYosysRunConfiguration(project, RtlumeYosysConfigurationType.getInstance(), "yosys-rel")
        c.workingDirectory = relative.toString()
        c.sourceFiles = mutableListOf("a.sv")
        val run = runToEnd(c)
        assertEquals(run.text(), 0, run.exit.get())
        val read = lines("argv").first { it.startsWith("read_verilog") }
        assertTrue(read, read.contains("\"${work.resolve("a.sv")}\""))
        assertEquals(work, Path.of(lines("cwd").single()).toRealPath())
    }

    private fun consoleFor(workingDirectory: String): ConsoleViewImpl {
        val configuration = RtlumeYosysRunConfiguration(project, RtlumeYosysConfigurationType.getInstance(), "test")
        configuration.workingDirectory = workingDirectory
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(configuration).build()
        val state = configuration.getState(executor, environment) as RtlumeYosysRunProfileState
        val method = state.javaClass.getDeclaredMethod("createConsole", Executor::class.java)
        method.isAccessible = true
        val console = method.invoke(state, executor) as ConsoleView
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

    fun testRelativePathLineUsesConfigurationWorkingDirectory() {
        Files.createDirectories(work.resolve("sub"))
        Files.writeString(work.resolve("sub/tb.sv"), "module tb; endmodule\n")
        assertTrue(hasLinkOnFirstLine(consoleFor(work.toString()), "sub/tb.sv:1: ERROR: msg"))
    }

    fun testMissingYosysFails() {
        installYosys()
        RtlumeSettings.getInstance().yosysPath = work.resolve("no-such-yosys").toString()
        val e = assertExecutionFails(sourceConfiguration())
        val m = e.message!!
        assertTrue("message: $m", m.contains("Configured yosys path") && m.contains("doesn't exist or isn't executable"))
    }
}
