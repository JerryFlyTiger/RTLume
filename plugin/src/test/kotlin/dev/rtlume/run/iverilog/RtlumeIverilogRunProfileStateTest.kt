package dev.rtlume.run.iverilog

import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.filters.Filter
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.application.ApplicationManager
import com.intellij.terminal.JBTerminalWidget
import com.intellij.terminal.TerminalExecutionConsole
import dev.rtlume.RtlumePlatformTestCase
import java.nio.file.Files

/**
 * [RtlumeIverilogRunProfileState.createConsole] (PLAN.md §4 M5b 第 2 輪冷讀
 * item 2): no existing test drove the platform enough to notice if this
 * regressed back to [com.intellij.execution.configurations.CommandLineState]'s
 * default plain console - every other test only looks at the raw
 * [com.intellij.execution.process.ProcessHandler].
 *
 * There is no public API to list a [TerminalExecutionConsole]'s registered
 * message filters, so this reaches into [JBTerminalWidget]'s private
 * hyperlink-filter chain via reflection and actually runs it against a line
 * [RtlumeIverilogConsoleFilter] is known to match (see
 * [RtlumeIverilogConsoleFilterTest]) - proving the filter [createConsole]
 * adds is the one wired into the console's own filter chain, not merely
 * that some [TerminalExecutionConsole] with matching type got built.
 */
class RtlumeIverilogRunProfileStateTest : RtlumePlatformTestCase() {

    fun testConsoleIsTerminalExecutionConsoleWithRtlumeFilterAttached() {
        val dir = Files.createTempDirectory("rtlume-console-test")
        val tbFile = dir.resolve("tb.sv")
        Files.writeString(tbFile, "module tb; endmodule\n")

        val configuration = RtlumeIverilogRunConfiguration(project, RtlumeIverilogConfigurationType.getInstance(), "test")
        configuration.workingDirectory = dir.toString()
        configuration.sourceFiles = mutableListOf(tbFile.toString())

        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder(project, executor).runProfile(configuration).build()
        val state = configuration.getState(executor, environment) as RtlumeIverilogRunProfileState
        val console = createConsole(state, executor)

        assertTrue("console is not a TerminalExecutionConsole: ${console.javaClass}", console is TerminalExecutionConsole)
        console as TerminalExecutionConsole

        val line = "$tbFile:1: error: something bad"
        val result = applyRegisteredFilters(console, line)
        assertNotNull(
            "RtlumeIverilogConsoleFilter is not wired into the console's hyperlink filter chain " +
                "(would fail if createConsole() reverted to CommandLineState's default console)",
            result,
        )
        assertTrue("no hyperlink produced for a line the filter should match", result!!.resultItems.isNotEmpty())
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

    /**
     * Reflects through [JBTerminalWidget]'s private `myHyperlinkFilter` ->
     * `CompositeFilterWrapper`'s private `filterWrapper` -> its
     * package-private `getCompositeFilter()` (the same chain
     * [JBTerminalWidget.addMessageFilter] feeds) and runs it, same as the
     * real terminal would on incoming output.
     */
    private fun applyRegisteredFilters(console: TerminalExecutionConsole, line: String): Filter.Result? {
        val widget = console.terminalWidget
        val hyperlinkFilterField = JBTerminalWidget::class.java.getDeclaredField("myHyperlinkFilter")
        hyperlinkFilterField.isAccessible = true
        val hyperlinkFilterAdapter = hyperlinkFilterField.get(widget)

        val filterWrapperField = hyperlinkFilterAdapter.javaClass.getDeclaredField("filterWrapper")
        filterWrapperField.isAccessible = true
        val filterWrapper = filterWrapperField.get(hyperlinkFilterAdapter)

        val getCompositeFilterMethod = filterWrapper.javaClass.getDeclaredMethod("getCompositeFilter")
        getCompositeFilterMethod.isAccessible = true

        return ApplicationManager.getApplication().runReadAction<Filter.Result?> {
            val compositeFilter = getCompositeFilterMethod.invoke(filterWrapper) as Filter
            compositeFilter.applyFilter(line, line.length)
        }
    }
}
