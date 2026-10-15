package dev.rtlume.run.verilator

import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.SimpleConfigurationType
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue

/** The Verilator Run Configuration type (PLAN.md M16 D1). Same shape as the iverilog one. */
class RtlumeVerilatorConfigurationType :
    SimpleConfigurationType(
        "RtlumeVerilatorConfigurationType",
        "Verilator",
        "Builds and runs a Verilog/SystemVerilog testbench with verilator --binary",
        NotNullLazyValue.lazy { AllIcons.RunConfigurations.Application },
    ) {

    override fun createTemplateConfiguration(project: Project): RunConfiguration =
        RtlumeVerilatorRunConfiguration(project, this, "Verilator")

    override fun getOptionsClass(): Class<out BaseState> = RtlumeVerilatorRunOptions::class.java

    override fun isEditableInDumbMode(): Boolean = true

    companion object {
        fun getInstance(): RtlumeVerilatorConfigurationType =
            ConfigurationTypeUtil.findConfigurationType(RtlumeVerilatorConfigurationType::class.java)
    }
}
