package dev.rtlume.run.cocotb

import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.testframework.TestConsoleProperties
import com.intellij.execution.testframework.sm.SMCustomMessagesParsing
import com.intellij.execution.testframework.sm.runner.OutputToGeneralTestEventsConverter
import com.intellij.execution.testframework.sm.runner.SMTRunnerConsoleProperties
import com.intellij.execution.testframework.sm.runner.SMTestLocator
import java.nio.file.Path

/**
 * Settings of the cocotb test tree (PLAN.md M22): the converter of [RtlumeCocotbEventsConverter] and
 * the locator for [workDir]. No rerun-failed action: the test filter can't take more than one test
 * (see [RtlumeCocotbTestFilter]), so the platform's default (none) stays. Running a single test again
 * is [RtlumeCocotbRunSingleTestAction], an action on the test tree's context menu.
 */
class RtlumeCocotbConsoleProperties(
    configuration: RunConfiguration,
    executor: Executor,
    private val workDir: Path,
) : SMTRunnerConsoleProperties(configuration, "cocotb", executor), SMCustomMessagesParsing {

    init {
        // Used by SMTestProxy.getDescriptor only: a double click on a failed node opens the first frame of its
        // traceback that this filter links (the platform's standard behaviour, "Open Source at Exception" in
        // the gear menu, platform property OPEN_FAILURE_LINE); a passed, skipped or suite node opens the `def` line. The links in the traceback panel
        // come from the `addMessageFilter` call in RtlumeCocotbRunProfileState.execute, not from here.
        addStackTraceFilter(RtlumeCocotbConsoleFilter(configuration.project))
    }

    override fun createTestEventsConverter(
        testFrameworkName: String,
        consoleProperties: TestConsoleProperties,
    ): OutputToGeneralTestEventsConverter = RtlumeCocotbEventsConverter()

    override fun getTestLocator(): SMTestLocator = RtlumeCocotbTestLocator(workDir)
}
