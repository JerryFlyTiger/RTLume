package dev.rtlume.run.iverilog

import com.intellij.execution.ExecutionBundle
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.lineMarker.ExecutorAction
import com.intellij.execution.lineMarker.RunLineMarkerContributor
import com.intellij.icons.AllIcons
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import java.util.function.Function

/**
 * Gutter run icon on the name token of a portless module (PLAN.md §4 M13-3
 * spec 2). Only the name leaf gets an [Info], so the icon appears once per
 * module and on the right line. Clicking it goes through
 * [RtlumeIverilogRunConfigurationProducer]'s module path. The tooltip is our
 * own because the platform's default one builds its DataContext from only
 * PROJECT and PSI_ELEMENT, which falls back to the file ("Run 'top.sv'").
 */
class RtlumeIverilogRunLineMarkerContributor : RunLineMarkerContributor() {

    override fun getInfo(element: PsiElement): Info? {
        RtlumePortlessModule.nameOf(element) ?: return null
        return Info(AllIcons.RunConfigurations.TestState.Run, ExecutorAction.getActions(0), ModuleTooltip)
    }

    /** A singleton so [Info] stays equal across calls for the same leaf. */
    private object ModuleTooltip : Function<PsiElement, String> {
        /**
         * Must never be null or empty: the platform reuses this as the gutter's `@NotNull` accessible name, and
         * an empty result is folded to null. A stale element (e.g. ports were added, daemon not refreshed)
         * therefore gets the Run executor's own action name ("Run") instead of a module-specific name.
         */
        override fun apply(element: PsiElement): String =
            RtlumePortlessModule.nameOf(element)?.let { ExecutionBundle.message("before.launch.run.certain.configuration", it) }
                ?: DefaultRunExecutor.getRunExecutorInstance().actionName
    }

    /** The producer makes file-level configurations for any RTLume file and `.f`; not one per gutter. */
    override fun producesAllPossibleConfigurations(file: PsiFile): Boolean = false
}
