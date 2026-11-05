package dev.rtlume.run.cocotb

import com.intellij.icons.AllIcons
import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionManager
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.runners.ExecutionUtil
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.configurations.RuntimeConfigurationException
import com.intellij.execution.configurations.RuntimeConfigurationWarning
import com.intellij.execution.testframework.AbstractTestProxy
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.ToolWindowId

/**
 * "Run cocotb Test 'module.name'" on a node of the cocotb test tree (PLAN.md M22-C2a): runs the
 * configuration that produced the tree again, with `COCOTB_TEST_FILTER` set to that one test.
 *
 * An action, not a run configuration producer: it needs no `Location` (the locator only looks in the
 * working directory) and it leaves no temporary configuration in the RunManager. It works on a clone
 * of the original configuration; the original keeps its filter. The module and the test name come from
 * the node's location URL `cocotb://<module>/<name>`, cut at the first `/` like [RtlumeCocotbTestLocator].
 * Only a node with a name that [RtlumeCocotbTestFilter.forSingleTest] accepts shows the action.
 *
 * The platform's start path doesn't call `checkConfiguration`, so it is called here.
 */
class RtlumeCocotbRunSingleTestAction : AnAction(AllIcons.Actions.Execute), DumbAware {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val target = target(e)
        val project = e.project
        val presentation = e.presentation
        if (project == null || target == null) {
            presentation.isEnabledAndVisible = false
            return
        }
        presentation.isVisible = true
        // mnemonic off: a `_` in the module name must not turn into a mnemonic
        presentation.setText("Run cocotb Test '${target.module}.${target.name}'", false)
        // The same directory can't run two makes at once (sim_build), so no rerun while any cocotb process
        // (this tree's, a rerun's, one from the toolbar) is still running there.
        presentation.isEnabled = !isRunningIn(project, target.original)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val target = target(e) ?: return
        val clone = target.original.clone() as RtlumeCocotbRunConfiguration
        clone.testFilter = target.filter
        // a rerun of a rerun's tree names itself after the configuration it came from, not after that rerun
        val baseName = target.original.getUserData(BASE_NAME) ?: target.original.name
        clone.putUserData(BASE_NAME, baseName)
        clone.name = "$baseName: ${target.module}.${target.name}"
        try {
            clone.checkConfiguration()
        } catch (_: RuntimeConfigurationWarning) {
            // e.g. no Makefile found: make -f may still work
        } catch (ex: RuntimeConfigurationException) {
            ExecutionUtil.handleExecutionError(project, ToolWindowId.RUN, clone, ExecutionException(ex.localizedMessage))
            return
        }
        val environment = ExecutionEnvironmentBuilder.create(DefaultRunExecutor.getRunExecutorInstance(), clone)
            .dataContext(e.dataContext)
            .build()
        ProgramRunnerUtil.executeConfiguration(environment, false, true)
    }

    /** True when a cocotb process that hasn't terminated (terminating counts) runs in [configuration]'s directory. */
    private fun isRunningIn(project: Project, configuration: RtlumeCocotbRunConfiguration): Boolean {
        val dir = try {
            cocotbDirectoryKey(resolveCocotbWorkDirectory(configuration.workingDirectory, project.basePath))
        } catch (_: ExecutionException) {
            return false
        }
        return runningProcesses(project)
            .any { !it.isProcessTerminated && it.getUserData(COCOTB_WORK_DIRECTORY) == dir }
    }

    /**
     * Where the running processes come from. A seam for tests only (they set it on their own instance): the
     * unit test mode never shows the run content, and the platform finds processes through the shown content.
     */
    internal var runningProcesses: (Project) -> List<ProcessHandler> =
        { ExecutionManager.getInstance(it).getRunningProcesses().toList() }

    companion object {
        /** On a clone made by this action: the name of the configuration it was made from. */
        private val BASE_NAME: Key<String> = Key.create("dev.rtlume.run.cocotb.baseName")
    }

    private class Target(val original: RtlumeCocotbRunConfiguration, val module: String, val name: String, val filter: String)

    private fun target(e: AnActionEvent): Target? {
        val original = e.getData(RunConfiguration.DATA_KEY) as? RtlumeCocotbRunConfiguration ?: return null
        if ((e.getData(AbstractTestProxy.DATA_KEYS)?.size ?: 0) > 1) return null
        val url = e.getData(AbstractTestProxy.DATA_KEY)?.locationUrl ?: return null
        val prefix = RtlumeCocotbTestLocator.PROTOCOL + "://"
        if (!url.startsWith(prefix)) return null
        val path = url.substring(prefix.length)
        val slash = path.indexOf('/')
        if (slash < 0) return null
        val module = path.substring(0, slash)
        val name = path.substring(slash + 1)
        val filter = RtlumeCocotbTestFilter.forSingleTest(module, name) ?: return null
        return Target(original, module, name, filter)
    }
}
