package dev.rtlume.run.verilator

import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.ui.ConsoleView
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.util.Key
import com.intellij.util.execution.ParametersListUtil
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.lint.RtlumeVerilatorPathResolver
import dev.rtlume.run.filelist.Filelist
import dev.rtlume.run.filelist.FilelistDiagnostic
import dev.rtlume.run.filelist.FilelistParser
import dev.rtlume.run.iverilog.RtlumeIverilogProcessHandler
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Runs [configuration] as two sequential processes into one console (PLAN.md
 * M16 D5): `verilator --binary` builds into a persistent per-configuration
 * directory (D4), then (only if that succeeded) `<buildDir>/sim` runs. Both
 * stages use plain pipes. The console is the default one plus
 * [RtlumeVerilatorConsoleFilter] (see [createConsole]).
 */
class RtlumeVerilatorRunProfileState(
    environment: ExecutionEnvironment,
    private val configuration: RtlumeVerilatorRunConfiguration,
) : CommandLineState(environment) {

    private companion object {
        val LOG = Logger.getInstance(RtlumeVerilatorRunProfileState::class.java)
    }

    /**
     * This run's source files, filled by [startProcess] once the filelist is
     * loaded. `CommandLineState.execute` calls `startProcess` before
     * `createConsole`, and the filter only reads this lazily, per output line.
     */
    @Volatile
    private var inputFiles: List<Path> = emptyList()

    override fun createConsole(executor: Executor): ConsoleView {
        val builder = TextConsoleBuilderFactory.getInstance().createBuilder(environment.project)
        builder.addFilter(
            RtlumeVerilatorConsoleFilter(
                environment.project,
                configuration.effectiveWorkingDirectory(),
            ) { inputFiles },
        )
        return builder.console
    }

    override fun startProcess(): ProcessHandler {
        val verilatorPath = resolveOrThrow(RtlumeVerilatorPathResolver.resolve(), "verilator")
        val workingDirectory = Path.of(configuration.effectiveWorkingDirectory())

        val filelist = loadFilelist(workingDirectory)
        inputFiles = filelist.files.map { workingDirectory.resolve(it) }
        if (filelist.diagnostics.isNotEmpty()) {
            // Blocking parser diagnostics: print them, run nothing (exit 1), like iverilog.
            val preamble = filelist.diagnostics.joinToString("\n", postfix = "\n") { it.render() }
            return RtlumeIverilogProcessHandler(emptyList(), preambleText = preamble)
        }

        val buildDir = chooseBuildDir(
            listOfNotNull(
                PathManager.getSystemDir(),
                System.getProperty("java.io.tmpdir")?.let { Path.of(it) },
            ),
            environment.project.locationHash,
            configuration.name,
        )
        val shim = try {
            prepareBuildDir(buildDir, realPathOrSelf(verilatorPath))
            writeLinebufShim(buildDir)
        } catch (e: IOException) {
            throw ExecutionException("Couldn't prepare the verilator build directory \"$buildDir\": ${e.message}", e)
        }
        val extraArgs = ParametersListUtil.parse(configuration.extraVerilatorArgs)
        val buildArgs = verilatorBuildArgs(
            buildDir,
            filelist,
            configuration.topModule,
            configuration.warningsFatal,
            configuration.traceEnabled,
            extraArgs,
            shim,
        )
        val buildCommand = GeneralCommandLine(verilatorPath)
            .withWorkDirectory(workingDirectory.toFile())
            .withParameters(buildArgs)
        val simCommand = GeneralCommandLine(buildDir.resolve(SIM_EXECUTABLE_NAME).toString())
            .withWorkDirectory(workingDirectory.toFile())
            .withParameters(ParametersListUtil.parse(configuration.extraSimulationArgs))
        val handler = RtlumeIverilogProcessHandler(listOf(buildCommand, simCommand), preambleText = null)
        // Exit 2 plus make's "No rule to make target" = stale paths (e.g. an SDK
        // move that the fingerprint can't see): drop the build directory so the
        // next run is a cold build instead of failing forever. Any other exit 2
        // (a simulation's own, a real compile error) keeps the warm build.
        val detector = MakeNoRuleDetector()
        handler.addProcessListener(
            object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    detector.onText(event.text)
                }

                override fun processTerminated(event: ProcessEvent) {
                    if (!shouldDeleteBuildDir(event.exitCode, detector.seen)) return
                    try {
                        deleteRecursivelyNoFollow(buildDir)
                    } catch (e: Exception) {
                        LOG.warn("Couldn't delete build directory $buildDir", e)
                    }
                }
            },
        )
        return handler
    }

    /** Filelist mode parses the `.f`; source-file mode wraps the files (resolved against the working directory) in a [Filelist]. */
    private fun loadFilelist(workingDirectory: Path): Filelist {
        if (configuration.filelistPath.isNotBlank()) {
            // Any IOException other than a missing file must surface as ExecutionException.
            val parser = FilelistParser(workingDirectory, System.getenv()) { p ->
                if (!Files.isRegularFile(p)) {
                    null
                } else {
                    try {
                        Files.readString(p)
                    } catch (e: IOException) {
                        throw ExecutionException("Couldn't read \"$p\": ${e.message}", e)
                    }
                }
            }
            return parser.parse(Path.of(configuration.filelistPath))
        }
        val files = configuration.sourceFiles.map { workingDirectory.resolve(it).normalize().toString() }
        return Filelist(files, emptyList(), emptyMap(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
    }

    private fun resolveOrThrow(resolution: RtlumeExecutablePathResolver.Resolution, command: String): String =
        when (resolution) {
            is RtlumeExecutablePathResolver.Resolution.Found -> resolution.path
            is RtlumeExecutablePathResolver.Resolution.NotFound -> throw ExecutionException(
                if (resolution.configuredPath.isBlank()) {
                    "Couldn't find $command on PATH. Configure it in Settings | Languages & Frameworks | RTLume."
                } else {
                    "Configured $command path (\"${resolution.configuredPath}\") doesn't exist or isn't executable."
                },
            )
        }
}

private fun FilelistDiagnostic.render(): String {
    val where = if (sourceFile != null) "$sourceFile${if (line != null) ":$line" else ""}: " else ""
    return "$where$message"
}
