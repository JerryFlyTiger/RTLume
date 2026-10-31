package dev.rtlume.run.iverilog

import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.util.Disposer
import dev.rtlume.RtlumePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path

/**
 * [RtlumeIverilogRunProfileState.createConsole] (PLAN.md §4 M5b 第 2 輪冷讀
 * item 2, M14-A): no other test drives the platform enough to notice if the
 * console type or the filter wiring regressed - every other test only looks at
 * the raw [com.intellij.execution.process.ProcessHandler].
 *
 * Prints a line [RtlumeIverilogConsoleFilter] is known to match (see
 * [RtlumeIverilogConsoleFilterTest]) into the console and checks a hyperlink
 * shows up, through the public [ConsoleViewImpl.getHyperlinks] path - proving
 * the filter [createConsole] adds is the one the console runs, not merely that
 * a [ConsoleViewImpl] was built.
 */
class RtlumeIverilogRunProfileStateTest : RtlumePlatformTestCase() {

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

    private fun newTempDir(prefix: String): Path = Files.createTempDirectory(prefix).also { tempDirs.add(it) }

    fun testConsoleIsStandardConsoleWithRtlumeFilterAttached() {
        val dir = newTempDir("rtlume-console-test")
        val tbFile = dir.resolve("tb.sv")
        Files.writeString(tbFile, "module tb; endmodule\n")

        val configuration = RtlumeIverilogRunConfiguration(project, RtlumeIverilogConfigurationType.getInstance(), "test")
        configuration.workingDirectory = dir.toString()
        configuration.sourceFiles = mutableListOf(tbFile.toString())

        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(configuration).build()
        val state = configuration.getState(executor, environment) as RtlumeIverilogRunProfileState
        val console = createConsole(state, executor)
        Disposer.register(testRootDisposable, console)

        assertTrue("console is not a ConsoleViewImpl: ${console.javaClass}", console is ConsoleViewImpl)
        console as ConsoleViewImpl
        console.component // creates the editor that hosts the hyperlinks

        console.print("$tbFile:1: error: something bad\n", ConsoleViewContentType.ERROR_OUTPUT)
        console.flushDeferredText()
        console.waitAllRequests()
        val hyperlinks = console.getHyperlinks()!!
        hyperlinks.waitForPendingFilters(5000)
        assertTrue(
            "RtlumeIverilogConsoleFilter is not wired into the console (no hyperlink for a line it should match)",
            hyperlinks.findAllHyperlinksOnLine(0).isNotEmpty(),
        )
    }

    /**
     * [RtlumeIverilogRunProfileState.createConsole] is `protected`
     * (overriding [com.intellij.execution.configurations.CommandLineState]),
     * so it isn't callable directly from a test in another package.
     */
    private fun createConsole(state: RtlumeIverilogRunProfileState, executor: com.intellij.execution.Executor): com.intellij.execution.ui.ConsoleView {
        val method = state.javaClass.getDeclaredMethod("createConsole", com.intellij.execution.Executor::class.java)
        method.isAccessible = true
        return method.invoke(state, executor) as com.intellij.execution.ui.ConsoleView
    }
}
