package dev.rtlume.run.cocotb

import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.testframework.sm.SMTestRunnerConnectionUtil
import com.intellij.openapi.util.Key
import com.intellij.util.execution.ParametersListUtil
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.run.iverilog.RtlumeIverilogProcessHandler
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Runs [configuration] as one `make` process in its working directory (PLAN.md M22-B2a). The console is
 * the SMTRunner test tree ([RtlumeCocotbConsoleProperties]) plus [RtlumeCocotbConsoleFilter] (traceback links).
 * The command line is built by [cocotbCommandLine] so it can be tested without starting a process.
 */
class RtlumeCocotbRunProfileState(
    environment: ExecutionEnvironment,
    private val configuration: RtlumeCocotbRunConfiguration,
) : CommandLineState(environment) {

    override fun execute(executor: Executor, runner: ProgramRunner<*>): ExecutionResult {
        val workDir = resolveWorkDirectory()
        val handler = startProcess(workDir)
        val properties = RtlumeCocotbConsoleProperties(configuration, executor, workDir)
        // Called before startNotify (the caller's): the platform's startNotified listener sends onStartTesting.
        val console = SMTestRunnerConnectionUtil.createAndAttachConsole("cocotb", handler, properties)
        // The console of the test tree gets its links from the filters added to it.
        console.addMessageFilter(RtlumeCocotbConsoleFilter(environment.project))
        return DefaultExecutionResult(console, handler)
    }

    /** Not resolvedWorkingDirectory() first: it turns a blank value into the project root. */
    private fun resolveWorkDirectory(): Path =
        resolveCocotbWorkDirectory(configuration.workingDirectory, environment.project.basePath)

    override fun startProcess(): ProcessHandler = startProcess(resolveWorkDirectory())

    private fun startProcess(workDir: Path): ProcessHandler {
        val makePath = resolveOrThrow(RtlumeMakePathResolver.resolve(), RtlumeMakePathResolver.COMMAND)
        return createCocotbHandler(configuration, makePath, RtlumeCocotbConfigPathResolver.resolve(), workDir)
    }

    internal companion object {
        const val SCOPE_NOTE =
            "Note: RTLume runs cocotb 2.x tests through the Makefile flow (make in the working directory). " +
                "The pytest runner (cocotb_tools pytest plugin) isn't supported."

        const val NO_COCOTB_CONFIG_NOTE =
            "cocotb-config was not found on PATH. If the Makefile uses \$(shell cocotb-config --makefiles), " +
                "set its path in Settings | Languages & Frameworks | RTLume."

        /** `/usr/bin/make` without usable Command Line Tools: broken or missing path (xcrun) or never installed (xcode-select). */
        val SHIM_OUTPUT_MARKERS = listOf(
            "xcrun: error: invalid active developer path",
            "xcode-select: note: No developer tools were found",
            "xcrun: error: active developer path (\"",
        )

        const val SHIM_HINT =
            "An Xcode command-line tool shim ran (make, or a tool the Makefile calls). " +
                "Install the Command Line Tools (xcode-select --install), " +
                "or set the make path in Settings | Languages & Frameworks | RTLume."
    }
}

/** The [cocotbDirectoryKey] of the working directory a cocotb process handler runs make in. */
internal val COCOTB_WORK_DIRECTORY: Key<Path> = Key.create("dev.rtlume.run.cocotb.workDirectory")

/**
 * The part of starting a run that follows the cocotb-config lookup: the PATH directory from
 * [cocotbConfigResolution], the command line, the handler with its preamble and the shim detector.
 */
internal fun createCocotbHandler(
    configuration: RtlumeCocotbRunConfiguration,
    makePath: String,
    cocotbConfigResolution: RtlumeExecutablePathResolver.Resolution,
    workDir: Path,
): ProcessHandler {
    val cocotbConfigDir = cocotbConfigDirectory(cocotbConfigResolution)
    val commandLine = cocotbCommandLine(configuration, makePath, cocotbConfigDir, workDir)
    val handler = RtlumeIverilogProcessHandler(
        listOf(commandLine),
        preambleText = cocotbPreamble(cocotbConfigDir == null),
    )
    // lets RtlumeCocotbRunSingleTestAction find a run that is still going in the same directory
    handler.putUserData(COCOTB_WORK_DIRECTORY, cocotbDirectoryKey(workDir))
    handler.addProcessListener(
        RtlumeXcodeShimDetector { hint -> handler.notifyTextAvailable("$hint\n", ProcessOutputTypes.STDERR) },
    )
    return handler
}

/**
 * The form in which two spellings of the same directory compare equal: the real path (symlinks, `/tmp` vs
 * `/private/tmp`), or the lexical absolute path when the directory can't be resolved.
 */
internal fun cocotbDirectoryKey(dir: Path): Path =
    try {
        dir.toRealPath()
    } catch (_: IOException) {
        dir.toAbsolutePath().normalize()
    }

/** First line is [RtlumeCocotbRunProfileState.SCOPE_NOTE]; [cocotbConfigMissing] adds the cocotb-config hint. */
internal fun cocotbPreamble(cocotbConfigMissing: Boolean): String {
    val lines = mutableListOf(RtlumeCocotbRunProfileState.SCOPE_NOTE)
    if (cocotbConfigMissing) lines += RtlumeCocotbRunProfileState.NO_COCOTB_CONFIG_NOTE
    return lines.joinToString("\n", postfix = "\n")
}

/**
 * The directory to run make in. A blank [raw] is an error, never the project root; a relative one is
 * resolved against [basePath]. The message of a missing directory carries the resolved absolute path.
 */
internal fun resolveCocotbWorkDirectory(raw: String, basePath: String?): Path {
    if (raw.isBlank()) throw ExecutionException("Specify the working directory (the directory with the Makefile).")
    val resolved = RtlumeCocotbRunConfiguration.resolveWorkingDirectory(raw, basePath)
    if (!Files.isDirectory(resolved)) {
        val absolute = resolved.toAbsolutePath().toString()
        val shown = if (absolute == raw) "\"$raw\"" else "\"$raw\" ($absolute)"
        throw ExecutionException("Working directory $shown doesn't exist.")
    }
    return resolved
}

internal fun resolveOrThrow(resolution: RtlumeExecutablePathResolver.Resolution, command: String): String =
    when (resolution) {
        is RtlumeExecutablePathResolver.Resolution.Found -> resolution.path
        is RtlumeExecutablePathResolver.Resolution.NotFound -> throw ExecutionException(notFoundMessage(resolution, command))
    }

private fun notFoundMessage(resolution: RtlumeExecutablePathResolver.Resolution.NotFound, command: String): String =
    if (resolution.configuredPath.isBlank()) {
        "Couldn't find $command on PATH. Configure it in Settings | Languages & Frameworks | RTLume."
    } else {
        "Configured $command path (\"${resolution.configuredPath}\") doesn't exist or isn't executable."
    }

/**
 * The directory of cocotb-config to put in front of the child's PATH, or null when it isn't on PATH
 * (the setting is empty: run anyway, the user may have an activated venv). An invalid configured path is an error.
 */
internal fun cocotbConfigDirectory(resolution: RtlumeExecutablePathResolver.Resolution): String? =
    when (resolution) {
        is RtlumeExecutablePathResolver.Resolution.Found -> File(resolution.path).absoluteFile.parent
        is RtlumeExecutablePathResolver.Resolution.NotFound ->
            if (resolution.configuredPath.isBlank()) {
                null
            } else {
                throw ExecutionException(notFoundMessage(resolution, RtlumeCocotbConfigPathResolver.COMMAND))
            }
    }

/**
 * `make [makeTarget] <makeArgs> COCOTB_TEST_FILTER=<filter>` in [workDir].
 *
 * The filter argument is always added, also for an empty filter: `COCOTB_TEST_FILTER=` clears a
 * variable of the same name left in the IDE environment. It comes last because make takes the last of
 * several command-line assignments to the same variable, so a `COCOTB_TEST_FILTER=` the user typed
 * into the make arguments can't override the Test filter field.
 * The same command-line assignment also overrides a default in the Makefile (`?=`) and a variable of
 * that name in the Run Configuration's environment variables; to filter, use the Test filter field.
 *
 * `COCOTB_ANSI_OUTPUT` defaults to `0` unless the user's environment variables set it. [cocotbConfigDir]
 * goes in front of the child's PATH (base: the effective environment's PATH, in which the configured
 * environment variables win over the parent's). The PATH block must stay after `withEnvironment` and
 * `withParentEnvironmentType`: the effective environment only reflects them once they are set.
 */
internal fun cocotbCommandLine(
    configuration: RtlumeCocotbRunConfiguration,
    makePath: String,
    cocotbConfigDir: String?,
    workDir: Path,
): GeneralCommandLine {
    val commandLine = GeneralCommandLine(makePath)
    if (configuration.makeTarget.isNotEmpty()) commandLine.addParameter(configuration.makeTarget)
    commandLine.addParameters(ParametersListUtil.parse(configuration.makeArgs))
    commandLine.addParameter(RtlumeCocotbTestFilter.makeArgument(configuration.testFilter))
    commandLine.withWorkDirectory(workDir.toFile())
    commandLine.withEnvironment(configuration.envs)
    commandLine.withParentEnvironmentType(
        if (configuration.passParentEnvs) GeneralCommandLine.ParentEnvironmentType.CONSOLE else GeneralCommandLine.ParentEnvironmentType.NONE,
    )
    if ("COCOTB_ANSI_OUTPUT" !in configuration.envs) commandLine.environment["COCOTB_ANSI_OUTPUT"] = "0"
    if (cocotbConfigDir != null) {
        val base = commandLine.effectiveEnvironment["PATH"]
        commandLine.environment["PATH"] = if (base.isNullOrEmpty()) cocotbConfigDir else cocotbConfigDir + File.pathSeparator + base
    }
    return commandLine
}

/**
 * Without usable Xcode Command Line Tools `/usr/bin/make` (and gcc, git, ...) is a shim that starts, prints
 * `xcrun: error: invalid active developer path` (broken tools), `xcrun: error: active developer path ("...")
 * does not exist` (Xcode.app removed while `xcode-select` still points at it) or `xcode-select: note: No
 * developer tools were found` (never installed) and exits non-zero. Calls [hint] once per run when one of
 * those texts shows up; output chunks may split the text, so the tail of the previous chunk is kept. Reader threads of stdout
 * and stderr both call [onTextAvailable], so the state is guarded; [hint] runs outside the lock.
 */
internal class RtlumeXcodeShimDetector(private val hint: (String) -> Unit) : ProcessListener {
    private val lock = Any()
    private var tail = ""
    private var hinted = false

    override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
        feed(event.text)
    }

    fun feed(text: String) {
        val fire = synchronized(lock) {
            if (hinted) return
            val window = tail + text
            if (isXcodeShimOutput(window)) {
                hinted = true
                true
            } else {
                tail = window.takeLast(RtlumeCocotbRunProfileState.SHIM_OUTPUT_MARKERS.maxOf { it.length } - 1)
                false
            }
        }
        if (fire) hint(RtlumeCocotbRunProfileState.SHIM_HINT)
    }
}

internal fun isXcodeShimOutput(text: String): Boolean =
    RtlumeCocotbRunProfileState.SHIM_OUTPUT_MARKERS.any { it in text }
