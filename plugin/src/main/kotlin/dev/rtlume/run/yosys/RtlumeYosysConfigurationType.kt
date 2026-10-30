package dev.rtlume.run.yosys

import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.SimpleConfigurationType
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue

/** The Yosys Synth Check Run Configuration type (PLAN.md M20). Same shape as the Verilator one. */
class RtlumeYosysConfigurationType :
    SimpleConfigurationType(
        "RtlumeYosysConfigurationType",
        "Yosys Synth Check",
        "Quick Yosys synthesis check of SystemVerilog sources",
        NotNullLazyValue.lazy { AllIcons.RunConfigurations.Application },
    ) {

    override fun createTemplateConfiguration(project: Project): RunConfiguration =
        RtlumeYosysRunConfiguration(project, this, "Yosys Synth Check")

    override fun getOptionsClass(): Class<out BaseState> = RtlumeYosysRunOptions::class.java

    override fun isEditableInDumbMode(): Boolean = true

    companion object {
        fun getInstance(): RtlumeYosysConfigurationType =
            ConfigurationTypeUtil.findConfigurationType(RtlumeYosysConfigurationType::class.java)
    }
}
