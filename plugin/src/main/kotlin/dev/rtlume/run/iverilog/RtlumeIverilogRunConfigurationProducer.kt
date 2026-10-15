package dev.rtlume.run.iverilog

import com.intellij.execution.configurations.ConfigurationFactory
import dev.rtlume.run.RtlumeSimulationRunConfigurationProducer

/**
 * iverilog's right-click "Create Run Configuration..." (PLAN.md §4 M5b spec
 * 4); the logic lives in [RtlumeSimulationRunConfigurationProducer].
 */
open class RtlumeIverilogRunConfigurationProducer : RtlumeSimulationRunConfigurationProducer<RtlumeIverilogRunConfiguration>() {

    override fun getConfigurationFactory(): ConfigurationFactory = RtlumeIverilogConfigurationType.getInstance()
}
