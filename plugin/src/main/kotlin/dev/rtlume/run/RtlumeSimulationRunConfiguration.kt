package dev.rtlume.run

import com.intellij.execution.configurations.RunConfiguration

/**
 * What a Run Configuration (iverilog, Verilator, and the Yosys synthesis check) exposes to the
 * shared [RtlumeSimulationRunConfigurationProducer] (PLAN.md M16-C1).
 */
interface RtlumeSimulationRunConfiguration : RunConfiguration {
    var filelistPath: String
    var sourceFiles: MutableList<String>
    var topModule: String
    var workingDirectory: String
}
