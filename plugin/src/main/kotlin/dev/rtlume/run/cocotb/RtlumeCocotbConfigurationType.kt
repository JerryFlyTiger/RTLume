package dev.rtlume.run.cocotb

import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.SimpleConfigurationType
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue

/** The cocotb Run Configuration type (PLAN.md M22). Same shape as the Yosys one. */
class RtlumeCocotbConfigurationType :
    SimpleConfigurationType(
        "RtlumeCocotbConfigurationType",
        "cocotb",
        "Run a cocotb Makefile and show the test results as a tree",
        NotNullLazyValue.lazy { AllIcons.RunConfigurations.Application },
    ) {

    override fun createTemplateConfiguration(project: Project): RunConfiguration =
        RtlumeCocotbRunConfiguration(project, this, "cocotb")

    override fun getOptionsClass(): Class<out BaseState> = RtlumeCocotbRunOptions::class.java

    override fun isEditableInDumbMode(): Boolean = true

    companion object {
        fun getInstance(): RtlumeCocotbConfigurationType =
            ConfigurationTypeUtil.findConfigurationType(RtlumeCocotbConfigurationType::class.java)
    }
}
