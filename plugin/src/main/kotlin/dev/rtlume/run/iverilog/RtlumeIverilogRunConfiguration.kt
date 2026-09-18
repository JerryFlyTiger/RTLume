package dev.rtlume.run.iverilog

import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.LocatableConfigurationBase
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.Path

/**
 * An iverilog/vvp Run Configuration (PLAN.md §4 M5b spec 2): either a `.f`
 * filelist ([filelistPath]) or one or more explicit source files
 * ([sourceFiles]), never both.
 */
class RtlumeIverilogRunConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    LocatableConfigurationBase<RtlumeIverilogRunOptions>(project, factory, name) {

    override fun getOptions(): RtlumeIverilogRunOptions = super.getOptions() as RtlumeIverilogRunOptions

    var filelistPath: String
        get() = options.filelistPath ?: ""
        set(value) {
            options.filelistPath = value
        }

    var sourceFiles: MutableList<String>
        get() = options.sourceFiles
        set(value) {
            options.sourceFiles = value
        }

    var topModule: String
        get() = options.topModule ?: ""
        set(value) {
            options.topModule = value
        }

    /** Empty means "use the project base directory" - resolved by [effectiveWorkingDirectory], never left empty at run time. */
    var workingDirectory: String
        get() = options.workingDirectory ?: ""
        set(value) {
            options.workingDirectory = value
        }

    var enableSv2012: Boolean
        get() = options.enableSv2012
        set(value) {
            options.enableSv2012 = value
        }

    var extraIverilogArgs: String
        get() = options.extraIverilogArgs ?: ""
        set(value) {
            options.extraIverilogArgs = value
        }

    var extraVvpArgs: String
        get() = options.extraVvpArgs ?: ""
        set(value) {
            options.extraVvpArgs = value
        }

    fun effectiveWorkingDirectory(): String = workingDirectory.ifBlank { project.basePath ?: "." }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = RtlumeIverilogRunConfigurationEditor()

    override fun checkConfiguration() {
        val hasFilelist = filelistPath.isNotBlank()
        val hasSourceFiles = sourceFiles.isNotEmpty()
        if (hasFilelist == hasSourceFiles) {
            throw RuntimeConfigurationError("Specify either a .f filelist or one or more source files, not both.")
        }
        if (hasFilelist && !Files.isRegularFile(Path.of(filelistPath))) {
            throw RuntimeConfigurationError("Filelist \"$filelistPath\" doesn't exist.")
        }
        if (hasSourceFiles) {
            val missing = sourceFiles.filterNot { Files.isRegularFile(Path.of(it)) }
            if (missing.isNotEmpty()) {
                throw RuntimeConfigurationError("Source file(s) don't exist: ${missing.joinToString(", ")}")
            }
        }
        if (!Files.isDirectory(Path.of(effectiveWorkingDirectory()))) {
            throw RuntimeConfigurationError("Working directory \"${effectiveWorkingDirectory()}\" doesn't exist.")
        }
    }

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
        RtlumeIverilogRunProfileState(environment, this)
}
