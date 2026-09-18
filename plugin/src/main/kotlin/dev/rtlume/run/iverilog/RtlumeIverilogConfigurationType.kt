package dev.rtlume.run.iverilog

import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.SimpleConfigurationType
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue

/**
 * The iverilog/vvp Run Configuration type (PLAN.md §4 M5b spec 2). A
 * [SimpleConfigurationType] doubles as its own single [com.intellij.execution.configurations.ConfigurationFactory]
 * (PLAN.md §4 M5 開工前偵察 1), matching `plugins/sh`'s `ShConfigurationType`.
 */
class RtlumeIverilogConfigurationType :
    SimpleConfigurationType(
        "RtlumeIverilogConfigurationType",
        "iverilog/vvp",
        "Compiles and runs a Verilog/SystemVerilog testbench with iverilog and vvp",
        NotNullLazyValue.lazy { AllIcons.RunConfigurations.Application },
    ) {

    override fun createTemplateConfiguration(project: Project): RunConfiguration =
        RtlumeIverilogRunConfiguration(project, this, "iverilog/vvp")

    override fun getOptionsClass(): Class<out BaseState> = RtlumeIverilogRunOptions::class.java

    override fun isEditableInDumbMode(): Boolean = true

    companion object {
        fun getInstance(): RtlumeIverilogConfigurationType =
            ConfigurationTypeUtil.findConfigurationType(RtlumeIverilogConfigurationType::class.java)
    }
}
