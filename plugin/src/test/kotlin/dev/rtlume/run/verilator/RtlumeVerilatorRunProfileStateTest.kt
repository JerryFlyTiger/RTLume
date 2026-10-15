package dev.rtlume.run.verilator

import com.intellij.execution.Executor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.util.Disposer
import dev.rtlume.RtlumePlatformTestCase
import java.nio.file.Files

/**
 * [RtlumeVerilatorRunProfileState.createConsole] wiring, like
 * RtlumeIverilogRunProfileStateTest: the filter must be on the console, and it
 * must get the configuration's working directory. Nothing is started.
 */
class RtlumeVerilatorRunProfileStateTest : RtlumePlatformTestCase() {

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
        val dir = Files.createTempDirectory("rtlume-vl-console-test")
        val tb = dir.resolve("tb.sv")
        Files.writeString(tb, "module tb; endmodule\n")
        val console = consoleFor(dir.toString())
        assertTrue(
            "RtlumeVerilatorConsoleFilter is not wired into the console",
            hasLinkOnFirstLine(console, "%Error: $tb:1:1: msg"),
        )
    }

    fun testRelativePathLineUsesConfigurationWorkingDirectory() {
        val dir = Files.createTempDirectory("rtlume-vl-console-test")
        Files.createDirectories(dir.resolve("sub"))
        Files.writeString(dir.resolve("sub/tb.sv"), "module tb; endmodule\n")
        val console = consoleFor(dir.toString())
        assertTrue(
            "filter did not get the configuration's working directory",
            hasLinkOnFirstLine(console, "%Error: sub/tb.sv:1:1: msg"),
        )
    }

    /** `createConsole` is `protected` (CommandLineState), so call it reflectively. */
    private fun createConsole(state: RtlumeVerilatorRunProfileState, executor: Executor): ConsoleView {
        val method = state.javaClass.getDeclaredMethod("createConsole", Executor::class.java)
        method.isAccessible = true
        return method.invoke(state, executor) as ConsoleView
    }
}
