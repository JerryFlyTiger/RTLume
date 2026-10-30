package dev.rtlume.run.yosys

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.util.Ref
import com.intellij.psi.PsiElement
import dev.rtlume.run.RtlumeSimulationRunConfigurationProducer

/**
 * Yosys Synth Check's right-click "Create Run Configuration..." (PLAN.md M20); the
 * logic lives in [RtlumeSimulationRunConfigurationProducer]. Names get a
 * " (Yosys)" suffix so they differ from iverilog's and Verilator's for the same context.
 *
 * Gutter popup ([ActionPlaces.EDITOR_GUTTER_POPUP]) and the gutter's Alt+Enter
 * intention ([ActionPlaces.INTENTION_MENU]): the gutter icon belongs to
 * the iverilog line marker contributor, and with several producers answering, the
 * platform turns its one-click `Run 'tb'` into a submenu
 * (`BaseRunConfigurationAction.update`: performGroup is false once there are
 * several configurations from context). So by default this producer makes
 * nothing there and the gutter stays the iverilog one-click. It does produce
 * once the RunManager already holds a Yosys configuration matching the
 * context ([findExistingConfiguration]): the platform's
 * `ConfigurationContext.findPreferredConfiguration` only keeps an existing
 * configuration that also shows up among the producers' results, so without
 * this a saved Yosys configuration would be ignored and the click would run
 * a new iverilog one. Command completion's Run command executes through the same
 * Alt+Enter wrapping, so it is covered too. The icon's direct left click
 * (`ICON_NAVIGATION`, only when its group has a single child) is not, and needs
 * not be: with no saved configuration it runs the first producer, iverilog.
 *
 * Editor right-click: with nothing saved all three are listed (registration
 * order: iverilog, Verilator, Yosys); once one is saved only that one remains
 * (platform behaviour for an existing configuration); with several saved they
 * tie and the first registered wins.
 */
open class RtlumeYosysRunConfigurationProducer : RtlumeSimulationRunConfigurationProducer<RtlumeYosysRunConfiguration>() {

    override fun getConfigurationFactory(): ConfigurationFactory = RtlumeYosysConfigurationType.getInstance()

    override fun configurationName(base: String): String = "$base (Yosys)"

    override fun setupConfigurationFromContext(
        configuration: RtlumeYosysRunConfiguration,
        context: ConfigurationContext,
        sourceElement: Ref<PsiElement>,
    ): Boolean {
        if (context.place in GUTTER_PLACES && findExistingConfiguration(context) == null) return false
        return super.setupConfigurationFromContext(configuration, context, sourceElement)
    }

    private companion object {
        /** Places where the gutter's Run item is shown: its popup and its Alt+Enter intention. */
        val GUTTER_PLACES = setOf(ActionPlaces.EDITOR_GUTTER_POPUP, ActionPlaces.INTENTION_MENU)
    }
}
