package dev.rtlume.run.cocotb

import com.intellij.execution.ExecutionListener
import com.intellij.execution.ExecutionManager
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.testframework.AbstractTestProxy
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.testFramework.LoggedErrorProcessor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeSharedFakeExecutable
import dev.rtlume.run.yosys.RtlumeYosysConfigurationType
import dev.rtlume.run.yosys.RtlumeYosysRunConfiguration
import dev.rtlume.settings.RtlumeSettings
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/**
 * PLAN.md M22-C2a: [RtlumeCocotbRunSingleTestAction], the "Run cocotb Test" entry of the test tree's
 * context menu. update() takes its inputs from the data context; actionPerformed runs a fake make.
 */
class RtlumeCocotbRunSingleTestActionTest : RtlumePlatformTestCase() {

    private val fakeMake = RtlumeSharedFakeExecutable.named("fake-make-cocotb-single")
    private val fakeCocotbConfig = RtlumeSharedFakeExecutable.named("fake-cocotb-config-single")
    // The unit test mode doesn't show the run content, and ExecutionManager finds processes through the shown content.
    private val action = RtlumeCocotbRunSingleTestAction().also { it.runningProcesses = { _: Project -> started.map { s -> s.third } } }
    private lateinit var work: Path
    private lateinit var marks: Path
    private lateinit var savedMakePath: String
    private lateinit var savedCocotbConfigPath: String
    private val descriptors = CopyOnWriteArrayList<RunContentDescriptor>()
    private val started = CopyOnWriteArrayList<Triple<String, ExecutionEnvironment, ProcessHandler>>()

    override fun setUp() {
        super.setUp()
        savedMakePath = RtlumeSettings.getInstance().makePath
        savedCocotbConfigPath = RtlumeSettings.getInstance().cocotbConfigPath
        work = Files.createTempDirectory("rtlume-cocotb-single-work").toRealPath()
        marks = Files.createTempDirectory("rtlume-cocotb-single-marks").toRealPath()
        project.messageBus.connect(testRootDisposable).subscribe(
            ExecutionManager.EXECUTION_TOPIC,
            object : ExecutionListener {
                override fun processStarting(executorId: String, env: ExecutionEnvironment) {
                    // the only way to get at the console of a run the action starts: its descriptor
                    env.callback = ProgramRunner.Callback { descriptors += it }
                }

                override fun processStarted(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler) {
                    started += Triple(executorId, env, handler)
                }
            },
        )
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
        step { started.forEach { (_, _, h) -> if (!h.isProcessTerminated) h.destroyProcess() } }
        // the editor of each console must be released before tearDown
        step { PlatformTestUtil.dispatchAllEventsInIdeEventQueue() }
        // a separate step: it must run when the dispatch above threw
        step {
            check(started.isEmpty() || descriptors.isNotEmpty()) { "no run content descriptor for ${started.size} started process(es)" }
        }
        // one step per descriptor: a dispose that throws must not skip the others
        descriptors.forEach { d -> step { Disposer.dispose(d) } }
        if (::savedMakePath.isInitialized) step { RtlumeSettings.getInstance().makePath = savedMakePath }
        if (::savedCocotbConfigPath.isInitialized) step { RtlumeSettings.getInstance().cocotbConfigPath = savedCocotbConfigPath }
        for (dir in listOf("work", "marks")) {
            val p = if (dir == "work") (if (::work.isInitialized) work else null) else (if (::marks.isInitialized) marks else null)
            if (p != null) step { check(p.toFile().deleteRecursively() && !Files.exists(p)) { "couldn't delete $p" } }
        }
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

    /** The fake make records what it saw into [marks] (not [work], which one test deletes). */
    private fun installMake() {
        fun v(name: String) = "'${marks.resolve(name)}'"
        fakeMake.install(
            """
            for a in "@@@" ; do printf '[%s]\n' "${'$'}a" >> ${v("argv")}; done
            n=0
            while [ -e ${v("hold")} ] && [ ! -e ${v("release")} ] && [ "§n" -lt 300 ]; do sleep 0.1; n=§((n+1)); done
            pwd > ${v("cwd")}
            printf '%s\n' "§{RTLUME_TEST_VAR-unset}" > ${v("testvar")}
            : > ${v("done")}
            exit 0
            """.trimIndent().replace("@@@", "${'$'}@").replace("§", "$") + "\n",
        )
        RtlumeSettings.getInstance().makePath = fakeMake.path
        RtlumeSettings.getInstance().cocotbConfigPath = fakeCocotbConfig.path
    }

    private fun lines(name: String): List<String> {
        val f = marks.resolve(name)
        return if (Files.exists(f)) Files.readAllLines(f) else emptyList()
    }

    private fun leaf(url: String?): SMTestProxy = SMTestProxy("t", false, url)

    private fun event(
        configuration: RunConfiguration?,
        proxy: AbstractTestProxy?,
        withProject: Boolean = true,
        selection: Array<AbstractTestProxy>? = null,
    ): AnActionEvent {
        val b = SimpleDataContext.builder()
        if (withProject) b.add(CommonDataKeys.PROJECT, project)
        if (selection != null) b.add(AbstractTestProxy.DATA_KEYS, selection)
        if (configuration != null) b.add(RunConfiguration.DATA_KEY, configuration)
        if (proxy != null) b.add(AbstractTestProxy.DATA_KEY, proxy)
        return TestActionEvent.createTestEvent(action, b.build())
    }

    private fun updated(
        configuration: RunConfiguration?,
        proxy: AbstractTestProxy?,
        withProject: Boolean = true,
        selection: Array<AbstractTestProxy>? = null,
    ): AnActionEvent {
        val e = event(configuration, proxy, withProject, selection)
        action.update(e)
        return e
    }

    private fun performAndWaitForMake(e: AnActionEvent) {
        action.actionPerformed(e)
        PlatformTestUtil.waitWithEventsDispatching("the fake make didn't finish", { Files.exists(marks.resolve("done")) }, 30)
    }

    // ---- update ----

    fun testLeafIsVisibleEnabledAndNamed() {
        val e = updated(newConfiguration(), leaf("cocotb://test_dff/passes"))
        assertTrue(e.presentation.isVisible)
        assertTrue(e.presentation.isEnabled)
        assertEquals("Run cocotb Test 'test_dff.passes'", e.presentation.text)
    }

    private fun assertHidden(e: AnActionEvent) {
        assertFalse(e.presentation.isVisible)
        assertFalse(e.presentation.isEnabled)
    }

    fun testSuiteNodeIsHidden() = assertHidden(updated(newConfiguration(), leaf("cocotb://test_dff")))

    fun testNoLocationUrlIsHidden() = assertHidden(updated(newConfiguration(), leaf(null)))

    fun testParametrizedNameIsHidden() = assertHidden(updated(newConfiguration(), leaf("cocotb://test_dff/func/arg=1")))

    fun testNameWithDashIsHidden() = assertHidden(updated(newConfiguration(), leaf("cocotb://test_dff/a-b")))

    fun testOtherProtocolIsHidden() = assertHidden(updated(newConfiguration(), leaf("pytest://test_dff/passes")))

    fun testRootNodeIsHidden() = assertHidden(updated(newConfiguration(), SMTestProxy.SMRootTestProxy()))

    fun testNonCocotbConfigurationIsHidden() {
        val yosys = RtlumeYosysRunConfiguration(project, RtlumeYosysConfigurationType.getInstance(), "yosys")
        assertHidden(updated(yosys, leaf("cocotb://test_dff/passes")))
    }

    fun testNoProxyIsHidden() = assertHidden(updated(newConfiguration(), null))

    fun testNoConfigurationIsHidden() = assertHidden(updated(null, leaf("cocotb://test_dff/passes")))

    /** Starts a run of [configuration] whose fake make stays until [release]; returns its handler. */
    private fun startHeld(configuration: RtlumeCocotbRunConfiguration): ProcessHandler {
        installMake()
        Files.createFile(marks.resolve("hold"))
        val before = started.size
        action.actionPerformed(event(configuration, leaf("cocotb://test_dff/passes")))
        PlatformTestUtil.waitWithEventsDispatching("the run didn't start", { started.size > before }, 30)
        PlatformTestUtil.waitWithEventsDispatching("no descriptor", { descriptors.size > before }, 30)
        return started.last().third
    }

    private fun release(handler: ProcessHandler) {
        Files.createFile(marks.resolve("release"))
        PlatformTestUtil.waitWithEventsDispatching("the run didn't end", { handler.isProcessTerminated }, 30)
    }

    fun testRunInTheSameDirectoryDisablesButKeepsVisible() {
        startHeld(newConfiguration())
        // a different configuration object on the same directory (a path spelled differently)
        val other = newConfiguration()
        other.workingDirectory = "$work/."
        val e = updated(other, leaf("cocotb://test_dff/passes"))
        assertTrue(e.presentation.isVisible)
        assertFalse(e.presentation.isEnabled)
    }

    fun testRunWithAbsoluteDirectoryDisablesARelativeSpelling() {
        startHeld(newConfiguration())
        // the light project's base path isn't a directory on disk, and a path through a missing directory doesn't resolve
        val base = Path.of(project.basePath!!)
        val created = !Files.exists(base)
        if (created) Files.createDirectories(base)
        try {
            val other = newConfiguration()
            other.workingDirectory = base.relativize(work).toString()
            assertFalse(other.workingDirectory, Path.of(other.workingDirectory).isAbsolute)
            assertFalse(updated(other, leaf("cocotb://test_dff/passes")).presentation.isEnabled)
        } finally {
            if (created) check(base.toFile().deleteRecursively() && !Files.exists(base)) { "couldn't delete $base" }
        }
    }

    fun testRunSpelledWithDotDisablesTheStandardSpelling() {
        val running = newConfiguration()
        running.workingDirectory = "$work/."
        startHeld(running)
        assertFalse(updated(newConfiguration(), leaf("cocotb://test_dff/passes")).presentation.isEnabled)
    }

    fun testRunThroughASymlinkDisablesTheRealDirectory() {
        val links = Files.createTempDirectory("rtlume-cocotb-single-links").toRealPath()
        try {
            val link = links.resolve("link")
            Files.createSymbolicLink(link, work)
            val running = newConfiguration()
            running.workingDirectory = link.toString()
            startHeld(running)
            assertFalse(updated(newConfiguration(), leaf("cocotb://test_dff/passes")).presentation.isEnabled)
        } finally {
            // delete the link itself first: deleteRecursively on it would walk into the real directory
            val link = links.resolve("link")
            if (Files.isSymbolicLink(link)) Files.delete(link)
            check(links.toFile().deleteRecursively() && !Files.exists(links)) { "couldn't delete $links" }
        }
    }

    fun testRunInTheRealDirectoryDisablesASymlinkSpelling() {
        val links = Files.createTempDirectory("rtlume-cocotb-single-links").toRealPath()
        try {
            val link = links.resolve("link")
            Files.createSymbolicLink(link, work)
            startHeld(newConfiguration())
            val other = newConfiguration()
            other.workingDirectory = link.toString()
            val e = updated(other, leaf("cocotb://test_dff/passes"))
            assertTrue(e.presentation.isVisible)
            assertFalse(e.presentation.isEnabled)
        } finally {
            // delete the link itself first: deleteRecursively on it would walk into the real directory
            val link = links.resolve("link")
            if (Files.isSymbolicLink(link)) Files.delete(link)
            check(links.toFile().deleteRecursively() && !Files.exists(links)) { "couldn't delete $links" }
        }
    }

    fun testRunInAnotherDirectoryDoesNotDisable() {
        startHeld(newConfiguration())
        val otherDir = Files.createTempDirectory("rtlume-cocotb-single-other").toRealPath()
        try {
            val other = newConfiguration()
            other.workingDirectory = otherDir.toString()
            assertTrue(updated(other, leaf("cocotb://test_dff/passes")).presentation.isEnabled)
        } finally {
            check(otherDir.toFile().deleteRecursively() && !Files.exists(otherDir)) { "couldn't delete $otherDir" }
        }
    }

    fun testFinishedRunDoesNotDisable() {
        val handler = startHeld(newConfiguration())
        release(handler)
        assertTrue(updated(newConfiguration(), leaf("cocotb://test_dff/passes")).presentation.isEnabled)
    }

    fun testMissingWorkingDirectoryDoesNotDisableUpdate() {
        val c = newConfiguration()
        c.workingDirectory = ""
        val e = updated(c, leaf("cocotb://test_dff/passes"))
        assertTrue(e.presentation.isVisible)
        assertTrue(e.presentation.isEnabled)
    }

    fun testMultiSelectionIsHidden() {
        val a = leaf("cocotb://test_dff/passes")
        val b = leaf("cocotb://test_dff/fails")
        assertHidden(updated(newConfiguration(), a, selection = arrayOf(a, b)))
    }

    fun testSingleSelectionIsVisible() {
        val a = leaf("cocotb://test_dff/passes")
        assertTrue(updated(newConfiguration(), a, selection = arrayOf(a)).presentation.isVisible)
    }

    fun testNoProjectIsHidden() = assertHidden(updated(newConfiguration(), leaf("cocotb://test_dff/passes"), withProject = false))

    fun testUpdateRunsInTheBackground() = assertEquals(ActionUpdateThread.BGT, action.actionUpdateThread)

    // ---- actionPerformed ----

    fun testRunsOnlyThatTestInTheOriginalWorkingDirectory() {
        installMake()
        val original = newConfiguration()
        original.testFilter = "^other$"
        original.envs = mutableMapOf("RTLUME_TEST_VAR" to "icarus")
        performAndWaitForMake(event(original, leaf("cocotb://test_dff/passes")))
        assertEquals("COCOTB_TEST_FILTER=^test_dff.passes\$\$", lines("argv").last().trim('[', ']'))
        assertEquals(work.toString(), lines("cwd").single())
        assertEquals("icarus", lines("testvar").single())
        assertEquals(1, started.size)
        // the original is untouched
        assertEquals("^other$", original.testFilter)
        assertEquals(mapOf("RTLUME_TEST_VAR" to "icarus"), original.envs)
        assertEquals("cocotb-test", original.name)
    }

    fun testTheRunConfigurationIsAnIndependentNamedClone() {
        installMake()
        val original = newConfiguration()
        original.envs = mutableMapOf("A" to "1")
        performAndWaitForMake(event(original, leaf("cocotb://test_dff/passes")))
        val profile = started.single().second.runProfile as RtlumeCocotbRunConfiguration
        assertNotSame(original, profile)
        assertEquals("cocotb-test: test_dff.passes", profile.name)
        assertEquals("^test_dff.passes$", profile.testFilter)
        profile.envs["B"] = "2"
        profile.envs["A"] = "changed"
        assertEquals(mapOf("A" to "1"), original.envs)
        assertEquals("", original.testFilter)
    }

    fun testRerunFromARerunTreeKeepsOneSuffix() {
        installMake()
        val original = newConfiguration()
        performAndWaitForMake(event(original, leaf("cocotb://test_dff/passes")))
        val first = started.single().second.runProfile as RtlumeCocotbRunConfiguration
        assertEquals("cocotb-test: test_dff.passes", first.name)
        Files.delete(marks.resolve("done"))
        performAndWaitForMake(event(first, leaf("cocotb://test_dff/fails")))
        val second = started.last().second.runProfile as RtlumeCocotbRunConfiguration
        assertEquals(2, started.size)
        assertEquals("cocotb-test: test_dff.fails", second.name)
        assertEquals("^test_dff.fails$", second.testFilter)
    }

    fun testMissingWorkingDirectoryDoesNotRun() {
        installMake()
        val original = newConfiguration()
        assertTrue(work.toFile().deleteRecursively())
        // ExecutionUtil.handleExecutionError reports through Logger.error in unit test mode: that is the proof the message went there
        val error = try {
            action.actionPerformed(event(original, leaf("cocotb://test_dff/passes")))
            null
        } catch (e: AssertionError) {
            e
        }
        assertNotNull("expected the error report", error)
        assertTrue(error!!.message, error.message!!.contains("cocotb-test: test_dff.passes") && error.message!!.contains("doesn't exist"))
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertTrue(started.isEmpty())
        assertFalse(Files.exists(marks.resolve("argv")))
        assertFalse(Files.exists(marks.resolve("done")))
    }

    fun testInvalidMakeTargetDoesNotRun() {
        // the run state itself accepts this (it passes the target as one argument): only checkConfiguration refuses it
        installMake()
        val original = newConfiguration()
        original.makeTarget = "two words"
        // handleExecutionError reports through Logger.error, which throws in unit test mode: swallow it so the
        // flow runs to its end and a missing `return` would start the process
        val errors = CopyOnWriteArrayList<String>()
        LoggedErrorProcessor.executeWith<RuntimeException>(object : LoggedErrorProcessor() {
            override fun processError(category: String, message: String, details: Array<out String>, t: Throwable?): Set<LoggedErrorProcessor.Action> {
                errors += message
                return emptySet()
            }
        }) {
            action.actionPerformed(event(original, leaf("cocotb://test_dff/passes")))
        }
        // processStarted comes asynchronously: for a bounded time no process may start (the fake make writes argv first thing)
        val deadline = System.nanoTime() + 3_000_000_000L
        while (System.nanoTime() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertTrue("a process started", started.isEmpty())
            assertFalse("the fake make ran", Files.exists(marks.resolve("argv")))
            Thread.sleep(50)
        }
        assertEquals(errors.toString(), 1, errors.size)
        assertTrue(errors.toString(), errors.single().contains("must not contain whitespace"))
    }

    fun testMissingMakefileIsOnlyAWarning() {
        installMake()
        assertTrue(RtlumeCocotbRunConfiguration.MAKEFILE_NAMES.none { Files.exists(work.resolve(it)) })
        performAndWaitForMake(event(newConfiguration(), leaf("cocotb://test_dff/passes")))
        assertEquals(1, started.size)
    }

    // ---- registration ----

    fun testRegisteredInTheTestTreePopupMenu() {
        val registered = ActionManager.getInstance().getAction("dev.rtlume.run.cocotb.RunSingleTest")
        assertNotNull(registered)
        val group = ActionManager.getInstance().getAction("TestTreePopupMenu") as ActionGroup
        val children = group.getChildren(null).toList()
        val index = children.indexOfFirst { it === registered }
        assertTrue(index >= 0)
        val runContext = children.indexOfFirst { it === ActionManager.getInstance().getAction("RunContextGroup") }
        assertTrue(runContext >= 0)
        assertTrue("action at $index, RunContextGroup at $runContext", index < runContext)
    }
}
