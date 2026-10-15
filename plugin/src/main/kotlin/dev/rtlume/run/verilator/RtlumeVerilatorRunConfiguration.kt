package dev.rtlume.run.verilator

import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.LocatableConfigurationBase
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import dev.rtlume.run.RtlumeSimulationRunConfiguration
import java.nio.file.Files
import java.nio.file.Path

/**
 * A Verilator Run Configuration (PLAN.md M16): either a `.f` filelist
 * ([filelistPath]) or explicit source files ([sourceFiles]), never both.
 */
class RtlumeVerilatorRunConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    LocatableConfigurationBase<RtlumeVerilatorRunOptions>(project, factory, name), RtlumeSimulationRunConfiguration {

    override fun getOptions(): RtlumeVerilatorRunOptions = super.getOptions() as RtlumeVerilatorRunOptions

    override var filelistPath: String
        get() = options.filelistPath ?: ""
        set(value) {
            options.filelistPath = value
        }

    override var sourceFiles: MutableList<String>
        get() = options.sourceFiles
        set(value) {
            options.sourceFiles = value
        }

    override var topModule: String
        get() = options.topModule ?: ""
        set(value) {
            options.topModule = value
        }

    /** Empty means "use the project base directory" - resolved by [effectiveWorkingDirectory]. */
    override var workingDirectory: String
        get() = options.workingDirectory ?: ""
        set(value) {
            options.workingDirectory = value
        }

    var warningsFatal: Boolean
        get() = options.warningsFatal
        set(value) {
            options.warningsFatal = value
        }

    var traceEnabled: Boolean
        get() = options.traceEnabled
        set(value) {
            options.traceEnabled = value
        }

    var extraVerilatorArgs: String
        get() = options.extraVerilatorArgs ?: ""
        set(value) {
            options.extraVerilatorArgs = value
        }

    var extraSimulationArgs: String
        get() = options.extraSimulationArgs ?: ""
        set(value) {
            options.extraSimulationArgs = value
        }

    fun effectiveWorkingDirectory(): String = workingDirectory.ifBlank { project.basePath ?: "." }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = RtlumeVerilatorRunConfigurationEditor()

    override fun checkConfiguration() {
        val hasFilelist = filelistPath.isNotBlank()
        val hasSourceFiles = sourceFiles.isNotEmpty()
        if (hasFilelist == hasSourceFiles) {
            throw RuntimeConfigurationError("Specify either a .f filelist or one or more source files, not both.")
        }
        // Relative paths resolve against the working directory, like ProfileState does.
        val workDir = Path.of(effectiveWorkingDirectory())
        if (!Files.isDirectory(workDir)) {
            throw RuntimeConfigurationError("Working directory \"${effectiveWorkingDirectory()}\" doesn't exist.")
        }
        if (hasFilelist && !Files.isRegularFile(workDir.resolve(filelistPath))) {
            throw RuntimeConfigurationError("Filelist \"$filelistPath\" doesn't exist.")
        }
        if (hasSourceFiles) {
            val missing = sourceFiles.filterNot { Files.isRegularFile(workDir.resolve(it)) }
            if (missing.isNotEmpty()) {
                throw RuntimeConfigurationError("Source file(s) don't exist: ${missing.joinToString(", ")}")
            }
        }
    }

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
        RtlumeVerilatorRunProfileState(environment, this)
}
