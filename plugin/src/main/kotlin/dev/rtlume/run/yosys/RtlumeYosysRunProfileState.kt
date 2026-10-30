package dev.rtlume.run.yosys

import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.ui.ConsoleView
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.run.filelist.Filelist
import dev.rtlume.run.filelist.FilelistDiagnostic
import dev.rtlume.run.filelist.FilelistParser
import dev.rtlume.run.iverilog.RtlumeIverilogProcessHandler
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Runs [configuration] as one yosys process (PLAN.md M20): `read_verilog`,
 * `hierarchy`, `synth`, `stat` via [yosysInvocation], plain pipes. The console
 * is the default one plus [RtlumeYosysConsoleFilter] (see [createConsole]).
 */
class RtlumeYosysRunProfileState(
    environment: ExecutionEnvironment,
    private val configuration: RtlumeYosysRunConfiguration,
) : CommandLineState(environment) {

    override fun createConsole(executor: Executor): ConsoleView {
        val builder = TextConsoleBuilderFactory.getInstance().createBuilder(environment.project)
        builder.addFilter(RtlumeYosysConsoleFilter(environment.project, workingDirectory().toString()))
        return builder.console
    }

    override fun startProcess(): ProcessHandler {
        val yosysPath = resolveOrThrow(RtlumeYosysPathResolver.resolve(), "yosys")
        val workingDirectory = workingDirectory()

        val filelist = loadFilelist(workingDirectory)
        if (filelist.diagnostics.isNotEmpty()) {
            // Blocking parser diagnostics: print them, run nothing (exit 1), like iverilog.
            val preamble = filelist.diagnostics.joinToString("\n", postfix = "\n") { it.render() }
            return RtlumeIverilogProcessHandler(emptyList(), preambleText = preamble)
        }

        val invocation = yosysInvocation(filelist, configuration.topModule, workingDirectory) { it.toRealPath() }
        val lines = mutableListOf(SCOPE_NOTE)
        lines += invocation.notes
        if (invocation.errors.isNotEmpty()) {
            lines += invocation.errors
            return RtlumeIverilogProcessHandler(emptyList(), preambleText = lines.joinToString("\n", postfix = "\n"))
        }
        // The process cwd must be the directory given to yosysInvocation: a relative -I depends on it.
        val command = GeneralCommandLine(yosysPath)
            .withWorkDirectory(workingDirectory.toFile())
            .withParameters(invocation.args)
        return RtlumeIverilogProcessHandler(listOf(command), preambleText = lines.joinToString("\n", postfix = "\n"))
    }

    /** Absolute, so source paths aren't resolved twice when the configured directory is relative; console filter and process cwd share it. */
    private fun workingDirectory(): Path = Path.of(configuration.effectiveWorkingDirectory()).toAbsolutePath()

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

    internal companion object {
        const val SCOPE_NOTE =
            "Note: yosys's built-in SystemVerilog frontend covers a subset. Classes, package imports inside modules and " +
                "concurrent assertions other than a plain assert property (expr) fail to parse; " +
                "interface/modport ports synthesize wrong with only a warning."
    }
}

private fun FilelistDiagnostic.render(): String {
    val where = if (sourceFile != null) "$sourceFile${if (line != null) ":$line" else ""}: " else ""
    return "$where$message"
}
