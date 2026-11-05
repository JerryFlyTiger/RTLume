package dev.rtlume.run.cocotb

import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.testframework.sm.SMTestRunnerConnectionUtil
import com.intellij.execution.testframework.sm.runner.SMTRunnerConsoleProperties
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeExecutablePathResolver.Resolution
import dev.rtlume.exec.RtlumeSharedFakeExecutable
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * PLAN.md M22-B2a: the make command line ([cocotbCommandLine], [resolveCocotbWorkDirectory], PATH, env),
 * the error messages, the preamble and the Xcode shim hint. Most cases call the pure functions; two run
 * a fake make end to end to show the wiring.
 */
class RtlumeCocotbRunProfileStateTest : RtlumePlatformTestCase() {

    private val fakeMake = RtlumeSharedFakeExecutable.named("fake-make-cocotb")
    private val fakeCocotbConfig = RtlumeSharedFakeExecutable.named("fake-cocotb-config")
    private lateinit var work: Path
    private lateinit var savedMakePath: String
    private lateinit var savedCocotbConfigPath: String

    override fun setUp() {
        super.setUp()
        savedMakePath = RtlumeSettings.getInstance().makePath
        savedCocotbConfigPath = RtlumeSettings.getInstance().cocotbConfigPath
        work = Files.createTempDirectory("rtlume-cocotb-run-test").toRealPath()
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
        if (::savedMakePath.isInitialized) step { RtlumeSettings.getInstance().makePath = savedMakePath }
        if (::savedCocotbConfigPath.isInitialized) step { RtlumeSettings.getInstance().cocotbConfigPath = savedCocotbConfigPath }
        if (::work.isInitialized) step { check(work.toFile().deleteRecursively() && !Files.exists(work)) { "couldn't delete $work" } }
        try {
            super.tearDown()
        } catch (t: Throwable) {
            failure?.addSuppressed(t) ?: run { failure = t }
        }
        failure?.let { throw it }
    }

    private fun newConfiguration(): RtlumeCocotbRunConfiguration {
        val c = RtlumeCocotbRunConfiguration(project, RtlumeCocotbConfigurationType.getInstance(), "cocotb-test")
        c.workingDirectory = work.toString()
        return c
    }

    private fun commandLine(c: RtlumeCocotbRunConfiguration, cocotbConfigDir: String? = null): GeneralCommandLine =
        cocotbCommandLine(c, "/fake/make", cocotbConfigDir, work)

    private fun params(c: RtlumeCocotbRunConfiguration): List<String> = commandLine(c).parametersList.list

    /** The fake make records what it saw into [work]; only sh builtins, so it also runs with an empty PATH. */
    private fun installMake(body: String = "") {
        fun v(name: String) = "'${work.resolve(name)}'"
        fakeMake.install(
            """
            for a in "@@@" ; do printf '[%s]\n' "${'$'}a" >> ${v("argv")}; done
            pwd > ${v("cwd")}
            printf '%s\n' "§{PATH%%:*}" > ${v("path1")}
            printf '%s\n' "§{COCOTB_ANSI_OUTPUT-unset}" > ${v("ansi")}
            printf '%s\n' "§{RTLUME_TEST_VAR-unset}" > ${v("testvar")}
            printf '%s\n' "§{HOME-unset}" > ${v("home")}
            $body
            exit 0
            """.trimIndent().replace("@@@", "${'$'}@").replace("§", "$") + "\n",
        )
        RtlumeSettings.getInstance().makePath = fakeMake.path
        RtlumeSettings.getInstance().cocotbConfigPath = fakeCocotbConfig.path
    }

    private fun lines(name: String): List<String> {
        val f = work.resolve(name)
        return if (Files.exists(f)) Files.readAllLines(f) else emptyList()
    }

    private fun execute(configuration: RtlumeCocotbRunConfiguration): ExecutionResult {
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(configuration).build()
        val state = configuration.getState(executor, environment) as RtlumeCocotbRunProfileState
        val result = state.execute(executor, environment.runner)
        Disposer.register(testRootDisposable, result.executionConsole) // the editor must be released before tearDown
        return result
    }

    private class Run(val output: StringBuilder, val exit: AtomicInteger, val events: MutableList<Pair<Key<*>, String>>) {
        fun text(): String = synchronized(output) { output.toString() }
    }

    private fun runToEnd(configuration: RtlumeCocotbRunConfiguration): Run = runHandler(execute(configuration).processHandler!!)

    private fun runHandler(handler: ProcessHandler): Run {
        val output = StringBuilder()
        val exit = AtomicInteger(Int.MIN_VALUE)
        val events = mutableListOf<Pair<Key<*>, String>>()
        handler.addProcessListener(
            object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    synchronized(output) {
                        output.append(event.text)
                        events += outputType to event.text
                    }
                }

                override fun processTerminated(event: ProcessEvent) {
                    exit.set(event.exitCode)
                }
            },
        )
        handler.startNotify()
        val run = Run(output, exit, events)
        val finished = handler.waitFor(30_000)
        if (!finished) handler.destroyProcess()
        assertTrue("did not terminate in 30 s, output: ${run.text()}", finished)
        return run
    }

    private fun assertExecutionFails(block: () -> Unit): ExecutionException {
        try {
            block()
        } catch (e: ExecutionException) {
            return e
        }
        fail("expected an ExecutionException")
        throw AssertionError()
    }

    // ---- command line ----

    fun testEmptyTargetAddsNoEmptyArgument() {
        val p = params(newConfiguration())
        assertEquals(listOf("COCOTB_TEST_FILTER="), p)
        assertFalse(p.any { it.isEmpty() })
    }

    fun testTargetIsTheFirstArgument() {
        val c = newConfiguration()
        c.makeTarget = "sim"
        c.makeArgs = "WAVES=1"
        assertEquals(listOf("sim", "WAVES=1", "COCOTB_TEST_FILTER="), params(c))
    }

    fun testQuotedMakeArgsAreSplit() {
        val c = newConfiguration()
        c.makeArgs = "SIM=icarus \"WAVES=1\""
        assertEquals(listOf("SIM=icarus", "WAVES=1", "COCOTB_TEST_FILTER="), params(c))
    }

    fun testFilterIsAlwaysLastAndDollarDoubled() {
        val c = newConfiguration()
        c.testFilter = "^m.t$"
        assertEquals("COCOTB_TEST_FILTER=^m.t$$", params(c).last())
    }

    fun testFilterFieldBeatsFilterInMakeArgs() {
        val c = newConfiguration()
        c.makeTarget = "sim"
        c.makeArgs = "COCOTB_TEST_FILTER=x"
        c.testFilter = "^a$"
        val p = params(c)
        assertEquals(listOf("sim", "COCOTB_TEST_FILTER=x", "COCOTB_TEST_FILTER=^a$$"), p)
    }

    // ---- working directory ----

    fun testRelativeWorkingDirectoryIsUnderTheBase() {
        Files.createDirectories(work.resolve("sim"))
        assertEquals(work.resolve("sim"), resolveCocotbWorkDirectory("sim", work.toString()))
    }

    fun testAbsoluteWorkingDirectoryIsKept() {
        assertEquals(work, resolveCocotbWorkDirectory(work.toString(), "/somewhere/else"))
    }

    fun testCommandLineUsesTheGivenDirectory() {
        assertEquals(work.toFile(), commandLine(newConfiguration()).workDirectory)
    }

    fun testBlankWorkingDirectoryIsAnErrorEvenWhenTheBaseIsARealDirectory() {
        for (blank in listOf("", "  ")) {
            val e = assertExecutionFails { resolveCocotbWorkDirectory(blank, work.toString()) }
            assertEquals("Specify the working directory (the directory with the Makefile).", e.message)
        }
    }

    fun testBlankWorkingDirectoryDoesNotRunMake() {
        installMake()
        val c = newConfiguration()
        c.workingDirectory = ""
        val e = assertExecutionFails { execute(c) }
        assertEquals("Specify the working directory (the directory with the Makefile).", e.message)
        assertTrue("make ran", lines("cwd").isEmpty())
    }

    fun testMissingWorkingDirectoryMessageHasTheResolvedPath() {
        val e = assertExecutionFails { resolveCocotbWorkDirectory("sim", work.toString()) }
        assertEquals("Working directory \"sim\" (${work.resolve("sim")}) doesn't exist.", e.message)
        val abs = work.resolve("nope").toString()
        val e2 = assertExecutionFails { resolveCocotbWorkDirectory(abs, null) }
        assertEquals("Working directory \"$abs\" doesn't exist.", e2.message)
    }

    fun testRelativeWorkingDirectoryIsResolvedAgainstTheProjectBase() {
        installMake()
        val base = Path.of(project.basePath!!)
        assertFalse("$base has the directory", Files.exists(base.resolve("rtlume-no-such-dir")))
        val c = newConfiguration()
        c.workingDirectory = "rtlume-no-such-dir"
        val e = assertExecutionFails { execute(c) }
        assertEquals(
            "Working directory \"rtlume-no-such-dir\" (${base.resolve("rtlume-no-such-dir")}) doesn't exist.",
            e.message,
        )
        assertTrue("make ran", lines("cwd").isEmpty())
    }

    fun testMissingRelativeDirectoryWithoutBaseShowsTheAbsolutePath() {
        assertFalse("the JVM cwd has the directory", Files.exists(Path.of("rtlume-no-such-dir")))
        val e = assertExecutionFails { resolveCocotbWorkDirectory("rtlume-no-such-dir", null) }
        val message = e.message!!
        val prefix = "Working directory \"rtlume-no-such-dir\" ("
        val suffix = ") doesn't exist."
        assertTrue(message, message.startsWith(prefix) && message.endsWith(suffix))
        val shown = Path.of(message.removePrefix(prefix).removeSuffix(suffix))
        assertTrue(message, shown.isAbsolute)
        assertEquals(Path.of("rtlume-no-such-dir").toAbsolutePath(), shown.normalize())
    }

    // ---- environment and PATH ----

    fun testCocotbConfigDirectoryIsFirstInPath() {
        val dir = File(fakeCocotbConfig.path).parent
        val path = commandLine(newConfiguration(), dir).environment["PATH"]!!
        assertEquals(dir, path.split(File.pathSeparator).first())
        assertTrue(path, path.length > dir.length) // the parent PATH follows
    }

    fun testNoCocotbConfigDirLeavesPathAlone() {
        // Only the case without a PATH setting tells: with envs PATH=/x the map holds "/x" whatever the code does.
        assertNull(commandLine(newConfiguration()).environment["PATH"])
    }

    fun testEnvPathIsTheBase() {
        val c = newConfiguration()
        c.envs = mutableMapOf("PATH" to "/x")
        assertEquals("/d${File.pathSeparator}/x", commandLine(c, "/d").environment["PATH"])
    }

    fun testWithoutParentEnvironmentPathIsOnlyTheDirectory() {
        val c = newConfiguration()
        c.passParentEnvs = false
        assertEquals("/d", commandLine(c, "/d").environment["PATH"])
    }

    fun testParentEnvironmentType() {
        val c = newConfiguration()
        assertEquals(GeneralCommandLine.ParentEnvironmentType.CONSOLE, commandLine(c).parentEnvironmentType)
        c.passParentEnvs = false
        assertEquals(GeneralCommandLine.ParentEnvironmentType.NONE, commandLine(c).parentEnvironmentType)
        assertNull(commandLine(c).effectiveEnvironment["HOME"])
    }

    fun testAnsiOutputDefaultsToZeroAndUserValueWins() {
        val c = newConfiguration()
        assertEquals("0", commandLine(c).environment["COCOTB_ANSI_OUTPUT"])
        c.envs = mutableMapOf("COCOTB_ANSI_OUTPUT" to "1")
        assertEquals("1", commandLine(c).environment["COCOTB_ANSI_OUTPUT"])
    }

    fun testUserEnvironmentIsPassedOn() {
        val c = newConfiguration()
        c.envs = mutableMapOf("RTLUME_TEST_VAR" to "v")
        assertEquals("v", commandLine(c).environment["RTLUME_TEST_VAR"])
    }

    // ---- error messages ----

    fun testMakeNotFoundMessages() {
        val empty = assertExecutionFails { resolveOrThrow(Resolution.NotFound(""), "make") }
        assertEquals("Couldn't find make on PATH. Configure it in Settings | Languages & Frameworks | RTLume.", empty.message)
        val bad = assertExecutionFails { resolveOrThrow(Resolution.NotFound("/no/make"), "make") }
        assertEquals("Configured make path (\"/no/make\") doesn't exist or isn't executable.", bad.message)
        assertEquals("/ok/make", resolveOrThrow(Resolution.Found("/ok/make"), "make"))
    }

    fun testCocotbConfigResolution() {
        assertEquals("/opt/bin", cocotbConfigDirectory(Resolution.Found("/opt/bin/cocotb-config")))
        assertNull(cocotbConfigDirectory(Resolution.NotFound("")))
        val e = assertExecutionFails { cocotbConfigDirectory(Resolution.NotFound("/no/cc")) }
        assertEquals("Configured cocotb-config path (\"/no/cc\") doesn't exist or isn't executable.", e.message)
    }

    fun testRelativeCocotbConfigPathGivesAnAbsoluteDirectory() {
        val relative = Path.of("").toAbsolutePath().relativize(Path.of(fakeCocotbConfig.path))
        assertFalse(relative.toString(), relative.isAbsolute)
        val dir = cocotbConfigDirectory(Resolution.Found(relative.toString()))!!
        assertTrue(dir, File(dir).isAbsolute)
        assertEquals(Path.of(fakeCocotbConfig.path).parent.toRealPath(), Path.of(dir).toRealPath())
    }

    fun testInvalidConfiguredMakeFailsTheRun() {
        installMake()
        RtlumeSettings.getInstance().makePath = work.resolve("no-such-make").toString()
        val e = assertExecutionFails { execute(newConfiguration()) }
        assertTrue(e.message, e.message!!.startsWith("Configured make path"))
    }

    fun testInvalidConfiguredCocotbConfigFailsTheRun() {
        installMake()
        RtlumeSettings.getInstance().cocotbConfigPath = work.resolve("no-such-cc").toString()
        val e = assertExecutionFails { execute(newConfiguration()) }
        assertTrue(e.message, e.message!!.startsWith("Configured cocotb-config path"))
        assertTrue("make ran", lines("cwd").isEmpty())
    }

    // ---- preamble and shim ----

    fun testPreambleFirstLineIsTheScopeNote() {
        assertEquals(
            "Note: RTLume runs cocotb 2.x tests through the Makefile flow (make in the working directory). The pytest runner (cocotb_tools pytest plugin) isn't supported.",
            cocotbPreamble(false).lines().first(),
        )
        assertEquals(RtlumeCocotbRunProfileState.SCOPE_NOTE, cocotbPreamble(true).lines().first())
    }

    fun testPreambleHintOnlyWhenCocotbConfigIsMissing() {
        assertEquals(RtlumeCocotbRunProfileState.SCOPE_NOTE + "\n", cocotbPreamble(false))
        val with = cocotbPreamble(true).lines()
        assertEquals(
            "cocotb-config was not found on PATH. If the Makefile uses \$(shell cocotb-config --makefiles), set its path in Settings | Languages & Frameworks | RTLume.",
            with[1],
        )
    }

    fun testShimOutputDetectionXcrunMarker() {
        assertTrue(isXcodeShimOutput("xcrun: error: invalid active developer path (/Library/Developer/CommandLineTools)"))
        assertFalse(isXcodeShimOutput("make: *** No rule to make target"))
    }

    fun testShimOutputDetectionActiveDeveloperPathMarker() {
        assertTrue(isXcodeShimOutput("xcrun: error: active developer path (\"/Applications/Xcode.app/Contents/Developer\") does not exist"))
    }

    fun testShimOutputDetectionXcodeSelectMarker() {
        assertTrue(isXcodeShimOutput("xcode-select: note: No developer tools were found, requesting install."))
    }

    fun testShimHintForEveryMarker() {
        for (marker in RtlumeCocotbRunProfileState.SHIM_OUTPUT_MARKERS) {
            val hints = mutableListOf<String>()
            RtlumeXcodeShimDetector { hints += it }.feed("$marker (x)\n")
            assertEquals(marker, listOf(RtlumeCocotbRunProfileState.SHIM_HINT), hints)
        }
    }

    fun testShimHintIsCalledOutsideTheLock() {
        val marker = RtlumeCocotbRunProfileState.SHIM_OUTPUT_MARKERS.first()
        val calls = AtomicInteger()
        val spawned = AtomicBoolean()
        var stuck = false
        var other: Thread? = null
        try {
            lateinit var d: RtlumeXcodeShimDetector
            d = RtlumeXcodeShimDetector {
                calls.incrementAndGet()
                // At most one extra thread, whatever the detector does: the flag is set before start(), so the chain ends at depth 2.
                if (!spawned.compareAndSet(false, true)) return@RtlumeXcodeShimDetector
                // Another reader thread feeds the marker while the hint runs: it needs the lock, so a hint inside the lock blocks it.
                val t = Thread { d.feed(marker) }.also { it.isDaemon = true }
                other = t
                t.start()
                t.join(5000)
                // Read right after the join, while the caller's lock (if any) is still held: the result is deterministic.
                stuck = t.isAlive
            }
            d.feed(marker)
            assertFalse("the other feed is stuck: hint runs under the lock", stuck)
            assertEquals("hint called once (the check and the set share one critical section)", 1, calls.get())
        } finally {
            other?.let {
                it.interrupt()
                it.join(1000)
            }
        }
    }

    fun testShimHintDoesNotClaimMakeItself() {
        assertTrue(RtlumeCocotbRunProfileState.SHIM_HINT.startsWith("An Xcode command-line tool shim ran (make, or a tool the Makefile calls)."))
    }

    fun testShimHintWhenTheMarkerIsMissingOnlyItsLastCharacter() {
        for (marker in RtlumeCocotbRunProfileState.SHIM_OUTPUT_MARKERS) {
            val hints = mutableListOf<String>()
            val d = RtlumeXcodeShimDetector { hints += it }
            d.feed("n".repeat(100) + marker.dropLast(1))
            assertTrue(marker, hints.isEmpty())
            d.feed(marker.last() + "\n")
            assertEquals(marker, listOf(RtlumeCocotbRunProfileState.SHIM_HINT), hints)
        }
    }

    fun testPreambleWiringWhenCocotbConfigIsMissing() {
        installMake()
        val run = runHandler(createCocotbHandler(newConfiguration(), fakeMake.path, Resolution.NotFound(""), work))
        assertEquals(run.text(), 0, run.exit.get())
        assertTrue(run.text(), run.text().contains(RtlumeCocotbRunProfileState.NO_COCOTB_CONFIG_NOTE))
        assertTrue(run.text(), run.text().startsWith(RtlumeCocotbRunProfileState.SCOPE_NOTE))
        assertTrue(lines("path1").single() != File(fakeCocotbConfig.path).parent) // PATH left alone
    }

    fun testPreambleWiringWhenCocotbConfigIsFound() {
        installMake()
        val run = runHandler(createCocotbHandler(newConfiguration(), fakeMake.path, Resolution.Found(fakeCocotbConfig.path), work))
        assertEquals(run.text(), 0, run.exit.get())
        assertFalse(run.text(), run.text().contains(RtlumeCocotbRunProfileState.NO_COCOTB_CONFIG_NOTE))
        assertEquals(File(fakeCocotbConfig.path).parent, lines("path1").single())
    }

    fun testShimHintOncePerRunEvenAcrossSplitChunks() {
        val hints = mutableListOf<String>()
        val d = RtlumeXcodeShimDetector { hints += it }
        d.feed("noise\nxcrun: error: inva")
        assertTrue(hints.isEmpty())
        d.feed("lid active developer path (x)\n")
        d.feed("xcrun: error: invalid active developer path (x)\n")
        assertEquals(listOf(RtlumeCocotbRunProfileState.SHIM_HINT), hints)
    }

    // ---- getState and end to end ----

    fun testGetStateIsProfileState() {
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val c = newConfiguration()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(c).build()
        assertTrue(c.getState(executor, environment) is RtlumeCocotbRunProfileState)
    }

    fun testFakeMakeSeesArgvCwdAndEnvironment() {
        installMake()
        val c = newConfiguration()
        c.makeTarget = "sim"
        c.makeArgs = "SIM=icarus \"WAVES=1\""
        c.testFilter = "^a.b$"
        c.envs = mutableMapOf("RTLUME_TEST_VAR" to "from-config")
        val run = runToEnd(c)
        assertEquals(run.text(), 0, run.exit.get())
        assertEquals(listOf("[sim]", "[SIM=icarus]", "[WAVES=1]", "[COCOTB_TEST_FILTER=^a.b$$]"), lines("argv"))
        assertEquals(work.toString(), lines("cwd").single())
        assertEquals(File(fakeCocotbConfig.path).parent, lines("path1").single())
        assertEquals("0", lines("ansi").single())
        assertEquals("from-config", lines("testvar").single())
        assertTrue(lines("home").single() != "unset") // the parent environment is passed by default
        assertEquals(RtlumeCocotbRunProfileState.SCOPE_NOTE, run.text().lines().first())
    }

    fun testFakeMakeWithoutParentEnvironment() {
        installMake()
        val c = newConfiguration()
        c.passParentEnvs = false
        c.envs = mutableMapOf("COCOTB_ANSI_OUTPUT" to "1", "PATH" to "/x")
        val run = runToEnd(c)
        assertEquals(run.text(), 0, run.exit.get())
        assertEquals("unset", lines("home").single())
        assertEquals("1", lines("ansi").single())
        assertEquals(File(fakeCocotbConfig.path).parent, lines("path1").single())
    }

    fun testShimHintIsPrintedOnceInTheProcessHandlerOutput() {
        installMake("printf 'xcrun: error: invalid active developer path (x)\\n' >&2\nprintf 'xcrun: error: invalid active developer path (x)\\n' >&2\nexit 1")
        val run = runToEnd(newConfiguration())
        assertEquals(run.text(), 1, run.exit.get())
        assertEquals(run.text(), 1, run.text().split(RtlumeCocotbRunProfileState.SHIM_HINT).size - 1)
    }

    fun testShimHintIsAStderrLineEndingWithNewline() {
        installMake("printf 'xcrun: error: invalid active developer path (x)\\n' >&2\nexit 1")
        val run = runToEnd(newConfiguration())
        val hint = synchronized(run.output) { run.events.filter { it.second.contains(RtlumeCocotbRunProfileState.SHIM_HINT) } }
        assertEquals(run.text(), 1, hint.size)
        assertEquals(ProcessOutputTypes.STDERR, hint.single().first)
        assertEquals(RtlumeCocotbRunProfileState.SHIM_HINT + "\n", hint.single().second)
    }

    // ---- console and test tree ----

    /** [pythonFile]: the file the fixture's traceback frames name is replaced by this one (the fixture has the author's path). */
    private fun fixtureMake(name: String, pythonFile: Path? = null): String {
        val fixture = work.resolve("$name.txt")
        var text = String(javaClass.getResourceAsStream("/cocotb/$name.txt")!!.readAllBytes(), Charsets.UTF_8)
        if (pythonFile != null) text = text.replace(Regex("File \"[^\"]*test_dff\\.py\""), Regex.escapeReplacement("File \"$pythonFile\""))
        Files.writeString(fixture, text)
        installMake("cat '$fixture'")
        return name
    }

    /** Runs the configuration through `execute`, waits for the end of the process and of the test tree. */
    private fun runWithTree(configuration: RtlumeCocotbRunConfiguration): SMTRunnerConsoleView {
        val result = execute(configuration)
        val console = result.executionConsole as SMTRunnerConsoleView
        console.component
        val handler = result.processHandler!!
        handler.startNotify()
        assertTrue("did not terminate in 30 s", handler.waitFor(30_000))
        PlatformTestUtil.waitWithEventsDispatching("the test tree didn't finish", { console.resultsViewer.testsRootNode.isFinal }, 30)
        return console
    }

    private fun SMTestProxy.tree(): List<String> =
        listOf("$name:${if (isInProgress) "running" else if (isPassed) "passed" else if (isDefect) "defect" else "other"}") +
            children.flatMap { c -> c.tree().map { "  $it" } }

    fun testTestTreeOfAPassFailRun() {
        fixtureMake("pass-fail")
        val console = runWithTree(newConfiguration())
        val root = console.resultsViewer.testsRootNode
        assertFalse("root still in progress", root.isInProgress)
        val tree = root.children.flatMap { it.tree() }
        assertEquals(tree.toString(), listOf("test_dff:defect", "  passes:passed", "  fails:defect"), tree)
        val failed = root.children.single().children.single { it.name == "fails" }
        assertTrue(failed.errorMessage ?: "", failed.errorMessage!!.isNotEmpty())
        assertTrue(failed.stacktrace ?: "", failed.stacktrace!!.contains("AssertionError"))
        assertEquals("cocotb://test_dff/fails", failed.locationUrl)
    }

    /**
     * The chain the platform walks on a double click: the node's location url, the locator built by `execute`,
     * the descriptor. A passed node opens the `def` line; a failed one the line of its traceback frame.
     */
    fun testNodesOfAPassFailRunNavigateToTheTestFile() {
        val py = work.resolve("test_dff.py")
        VfsRootAccess.allowRootAccess(testRootDisposable, work.toString())
        Files.writeString(
            py,
            "import cocotb\n\n\n@cocotb.test()\nasync def passes(dut):\n    pass\n\n\n" +
                "@cocotb.test()\nasync def fails(dut):\n    await Timer(1)\n" + "    # padding\n".repeat(5) +
                "    assert dut.q.value == 1\n", // line 17, as in the fixture's traceback
        )
        fixtureMake("pass-fail", py)
        val console = runWithTree(newConfiguration())
        val properties = console.properties
        val nodes = console.resultsViewer.testsRootNode.children.single().children
        val scope = GlobalSearchScope.allScope(project)

        val passes = nodes.single { it.name == "passes" }
        val passesLocation = passes.getLocation(project, scope) ?: throw AssertionError("no location for passes")
        assertEquals(py, Path.of(passesLocation.virtualFile!!.path))
        val passesTarget = passes.getDescriptor(passesLocation, properties) as OpenFileDescriptor
        assertEquals(4, passesTarget.line) // "async def passes" is line 5

        val fails = nodes.single { it.name == "fails" }
        val failsLocation = fails.getLocation(project, scope) ?: throw AssertionError("no location for fails")
        assertEquals(py, Path.of(failsLocation.virtualFile!!.path))
        assertEquals(9, (failsLocation.navigatable as OpenFileDescriptor).line) // "async def fails" is line 10
        // the platform wraps the traceback frame link of a failed node in its own Navigatable
        val failsNavigatable = fails.getDescriptor(failsLocation, properties)!!
        assertTrue(failsNavigatable.javaClass.toString(), failsNavigatable is SMTRunnerConsoleProperties.FileHyperlinkNavigatable)
        val failsTarget = (failsNavigatable as SMTRunnerConsoleProperties.FileHyperlinkNavigatable).openFileDescriptor!!
        assertEquals(py, Path.of(failsTarget.file.path))
        // the descriptor of a hyperlink may carry an offset instead of a line
        val failsLine = if (failsTarget.line >= 0) failsTarget.line
        else FileDocumentManager.getInstance().getDocument(failsTarget.file)!!.getLineNumber(failsTarget.offset)
        assertEquals(16, failsLine) // the traceback frame "line 17", not the def line
    }

    fun testRootIsNotLeftRunningWhenMakeFailsWithoutTests() {
        installMake("printf 'make: *** No rule to make target x.\\n' >&2\nexit 2")
        val console = runWithTree(newConfiguration())
        val root = console.resultsViewer.testsRootNode
        assertFalse(root.isInProgress)
        assertTrue(root.children.isEmpty())
    }

    fun testExecuteDoesNotStartTheProcessBeforeTheCaller() {
        installMake("echo started >> '${work.resolve("started")}'")
        val result = execute(newConfiguration())
        assertTrue("process was started by execute", lines("started").isEmpty())
        val handler = result.processHandler!!
        handler.startNotify()
        assertTrue(handler.waitFor(30_000))
    }

    fun testConsolePropertiesHaveNoRerunAction() {
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val properties = RtlumeCocotbConsoleProperties(newConfiguration(), executor, work)
        assertTrue(properties.createTestEventsConverter("cocotb", properties) is RtlumeCocotbEventsConverter)
        assertTrue(properties.testLocator is RtlumeCocotbTestLocator)
        val console = SMTestRunnerConnectionUtil.createConsole("cocotb", properties)
        Disposer.register(testRootDisposable, console)
        assertNull(properties.createRerunFailedTestsAction(console))
    }

    private fun innerConsole(console: SMTRunnerConsoleView): ConsoleViewImpl {
        val inner = console.console
        assertTrue("not a ConsoleViewImpl: ${inner.javaClass}", inner is ConsoleViewImpl)
        inner as ConsoleViewImpl
        inner.component // creates the editor that hosts the hyperlinks
        return inner
    }

    private fun hasLinkOnFirstLine(text: String): Boolean {
        installMake("")
        val result = execute(newConfiguration())
        val console = result.executionConsole as SMTRunnerConsoleView
        val inner = innerConsole(console)
        inner.print("$text\n", ConsoleViewContentType.ERROR_OUTPUT)
        inner.flushDeferredText()
        inner.waitAllRequests()
        val hyperlinks = inner.getHyperlinks()!!
        hyperlinks.waitForPendingFilters(5000)
        return hyperlinks.findAllHyperlinksOnLine(0).isNotEmpty()
    }

    fun testConsoleLinksATracebackFrameOfAnExistingFile() {
        val py = work.resolve("test_x.py")
        Files.writeString(py, "import cocotb\n\nasync def test_x(dut):\n    pass\n")
        assertTrue(hasLinkOnFirstLine("  File \"$py\", line 3, in test_x"))
    }

    fun testConsoleDoesNotLinkARelativeTracebackFrame() {
        Files.writeString(work.resolve("test_x.py"), "x = 1\n")
        assertFalse(hasLinkOnFirstLine("  File \"test_x.py\", line 1, in test_x"))
    }

    fun testDirectoryKeyOfAMissingPathIsLexicallyNormalized() {
        val tmp = Files.createTempDirectory("rtlume-cocotb-key").toRealPath()
        try {
            val missing = tmp.resolve("nope")
            assertFalse(Files.exists(missing))
            assertEquals(missing.resolve("b"), cocotbDirectoryKey(missing.resolve("a").resolve("..").resolve("b")))
        } finally {
            check(tmp.toFile().deleteRecursively() && !Files.exists(tmp)) { "couldn't delete $tmp" }
        }
    }

    fun testDirectoryKeyOfAnExistingDirectoryIsItsRealPath() {
        val tmp = Files.createTempDirectory("rtlume-cocotb-key").toRealPath()
        try {
            val dir = Files.createDirectories(tmp.resolve("d"))
            // only toRealPath resolves a symlink; a lexical normalize can't produce the expected value
            val link = tmp.resolve("link")
            Files.createSymbolicLink(link, dir)
            assertEquals(dir.toRealPath(), cocotbDirectoryKey(link))
        } finally {
            // delete the link itself first: deleteRecursively on it would walk into the real directory
            val link = tmp.resolve("link")
            if (Files.isSymbolicLink(link)) Files.delete(link)
            check(tmp.toFile().deleteRecursively() && !Files.exists(tmp)) { "couldn't delete $tmp" }
        }
    }
}
