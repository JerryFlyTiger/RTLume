package dev.rtlume.run.cocotb

import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.LocatableConfigurationBase
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.configurations.RuntimeConfigurationWarning
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.Path

/**
 * A cocotb Run Configuration (PLAN.md M22): runs `make` in [workingDirectory] ([getState] returns
 * a [RtlumeCocotbRunProfileState]).
 */
class RtlumeCocotbRunConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    LocatableConfigurationBase<RtlumeCocotbRunOptions>(project, factory, name) {

    override fun getOptions(): RtlumeCocotbRunOptions = super.getOptions() as RtlumeCocotbRunOptions

    /** The directory holding the Makefile. */
    var workingDirectory: String
        get() = options.workingDirectory ?: ""
        set(value) {
            options.workingDirectory = value
        }

    /** Empty means make's default target. */
    var makeTarget: String
        get() = options.makeTarget ?: ""
        set(value) {
            options.makeTarget = value
        }

    var makeArgs: String
        get() = options.makeArgs ?: ""
        set(value) {
            options.makeArgs = value
        }

    /** Value of `COCOTB_TEST_FILTER`; see [RtlumeCocotbTestFilter]. */
    var testFilter: String
        get() = options.testFilter ?: ""
        set(value) {
            options.testFilter = value
        }

    var envs: MutableMap<String, String>
        get() = options.envs
        set(value) {
            options.envs = value
        }

    var passParentEnvs: Boolean
        get() = options.passParentEnvs
        set(value) {
            options.passParentEnvs = value
        }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = RtlumeCocotbRunConfigurationEditor(project)

    /**
     * [workingDirectory] as a path: an absolute path as is, a relative one against the project
     * root. Only when the project has no base path (a default project) the base is `.`, so the
     * result stays relative and resolves against the process cwd. This differs from Yosys, Iverilog and Verilator, whose
     * `effectiveWorkingDirectory` is `ifBlank { basePath }`: they only swap a blank value for the
     * project root and still resolve a non-blank relative path against the process cwd. Here a
     * blank value is an error in [checkConfiguration]. [RtlumeCocotbRunProfileState] resolves the
     * directory with the same [resolveWorkingDirectory].
     */
    fun resolvedWorkingDirectory(): Path = resolveWorkingDirectory(workingDirectory, project.basePath)

    override fun checkConfiguration() {
        if (workingDirectory.isBlank()) {
            throw RuntimeConfigurationError("Specify the working directory (the directory with the Makefile).")
        }
        val workDir = resolvedWorkingDirectory()
        if (!Files.isDirectory(workDir)) {
            throw RuntimeConfigurationError("Working directory \"$workingDirectory\" doesn't exist.")
        }
        if (makeTarget.any { it.isWhitespace() }) {
            throw RuntimeConfigurationError("Make target \"$makeTarget\" must not contain whitespace. Put extra arguments in the make arguments field.")
        }
        if (testFilter.isNotEmpty() && !RtlumeCocotbTestFilter.isShellSafe(testFilter)) {
            throw RuntimeConfigurationError(
                "Test filter \"$testFilter\" has characters that are not shell safe. " +
                    "cocotb's Makefile.inc puts COCOTB_TEST_FILTER into a shell command without quotes. " +
                    "Use only letters, digits and _ . ^ * + ? [ ] { } , - (and $ as the last character).",
            )
        }
        if (MAKEFILE_NAMES.none { Files.isRegularFile(workDir.resolve(it)) }) {
            throw RuntimeConfigurationWarning("No Makefile found in \"$workingDirectory\". Ignore this if the make arguments use -f.")
        }
    }

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState = RtlumeCocotbRunProfileState(environment, this)

    companion object {
        /**
         * [raw] kept when absolute, else resolved against [basePath]. When [raw] is relative and [basePath] is null
         * the base is `.`, so the result is relative (it resolves against the process cwd), not absolute.
         */
        fun resolveWorkingDirectory(raw: String, basePath: String?): Path {
            val path = Path.of(raw)
            return if (path.isAbsolute) path else Path.of(basePath ?: ".").resolve(path)
        }

        val MAKEFILE_NAMES = listOf("Makefile", "makefile", "GNUmakefile")
    }
}
