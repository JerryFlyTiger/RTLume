package dev.rtlume.run.iverilog

import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.PtyCommandLine
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.ui.ConsoleView
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.util.io.FileUtil
import com.intellij.terminal.TerminalExecutionConsoleBuilder
import com.intellij.util.execution.ParametersListUtil
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.run.filelist.FilelistDiagnostic
import dev.rtlume.run.filelist.FilelistParser
import dev.rtlume.run.filelist.toIverilogArgs
import dev.rtlume.run.filelist.writeIverilogCommandFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Runs [configuration] as two sequential processes into one console (PLAN.md
 * §4 M5b spec 3): `iverilog` compiles, then (only if that succeeded) `vvp`
 * simulates. There is no platform base class for a two-stage run (PLAN.md
 * §4 M5 開工前偵察 1), so [startProcess] builds a single
 * [RtlumeIverilogProcessHandler] that sequences both.
 *
 * [createConsole] uses [com.intellij.terminal.TerminalExecutionConsole], not
 * the plain console a bare [CommandLineState] would build (PLAN.md §4 M5b
 * 第 1 輪冷讀 item 2): both stages run under a PTY (see [startProcess]), and
 * a PTY's line discipline writes `\r\n`, not `\n` - a plain [ConsoleView]
 * shows that `\r` as a literal character, but a real terminal emulator
 * renders it correctly. It keeps [RtlumeIverilogConsoleFilter] working via
 * [com.intellij.terminal.TerminalExecutionConsole.addMessageFilter] instead
 * of the usual [addConsoleFilters]/`TextConsoleBuilder.filters`, which only
 * feed the console [CommandLineState.createConsole] would have built itself.
 */
class RtlumeIverilogRunProfileState(
    environment: ExecutionEnvironment,
    private val configuration: RtlumeIverilogRunConfiguration,
) : CommandLineState(environment) {

    override fun createConsole(executor: Executor): ConsoleView {
        // TerminalExecutionConsoleBuilder, not the (Project, ProcessHandler?)
        // constructor directly - that one is deprecated (verifyPlugin must
        // stay clean of deprecated API, PLAN.md §5). CommandLineState.execute()
        // calls console.attachToProcess(processHandler) itself right after
        // this returns, so this does not need the handler at all.
        val console = TerminalExecutionConsoleBuilder(environment.project).build()
        console.addMessageFilter(RtlumeIverilogConsoleFilter(environment.project, configuration.effectiveWorkingDirectory()))
        return console
    }

    override fun startProcess(): ProcessHandler {
        val iverilogPath = resolveOrThrow(RtlumeIverilogPathResolver.resolve(), "iverilog")
        val vvpPath = resolveOrThrow(RtlumeVvpPathResolver.resolve(), "vvp")

        val workingDirectory = Path.of(configuration.effectiveWorkingDirectory())
        val simDir = Files.createDirectories(
            PathManager.getSystemDir().resolve("rtlume").resolve("sim").resolve(UUID.randomUUID().toString()),
        )
        val outVvp = simDir.resolve("out.vvp")

        // From here to the RtlumeIverilogProcessHandler below (exclusive),
        // any failure (e.g. buildCompileArgs's ExecutionException on an
        // unreadable filelist, PLAN.md §4 M5b 第 2 輪冷讀 item 1) escapes
        // before the handler - and its cleanup listener - exist, so simDir
        // would otherwise leak forever: delete it ourselves and rethrow.
        val (preamble, stages) = try {
            val (compileArgs, diagnostics, blocking) = buildCompileArgs(workingDirectory, simDir)

            // Both stages run under a PTY (PLAN.md §4 M5b 第 1 輪冷讀 item 2):
            // constructing PtyCommandLine directly, rather than going through
            // PtyCommandLine.isEnabled(), does not consult the
            // `run.processes.with.pty` registry key - that key exists for
            // callers who want to *fall back* to a pipe, which would bring
            // back the buffering problem this fixes. iverilog itself doesn't
            // need a PTY (it never blocks on stdout buffering the way a
            // never-exiting `vvp` simulation does), but runs under one too so
            // both stages go through the exact same handler/reader path.
            val iverilogCommand = PtyCommandLine(
                GeneralCommandLine(iverilogPath)
                    .withWorkDirectory(workingDirectory.toFile())
                    .withParameters(compileArgs(outVvp)),
            )

            val vvpArgs = mutableListOf("-N", outVvp.toString())
            if (configuration.extraVvpArgs.isNotBlank()) vvpArgs += ParametersListUtil.parse(configuration.extraVvpArgs)
            val vvpCommand = PtyCommandLine(
                GeneralCommandLine(vvpPath)
                    .withWorkDirectory(workingDirectory.toFile())
                    .withParameters(vvpArgs),
            )

            val preamble = if (diagnostics.isEmpty()) null else diagnostics.joinToString("\n", postfix = "\n") { it.render() }
            val stages = if (blocking) emptyList() else listOf(iverilogCommand, vvpCommand)
            preamble to stages
        } catch (e: Throwable) {
            FileUtil.delete(simDir.toFile())
            throw e
        }
        return RtlumeIverilogProcessHandler(stages, closeStdinForLastStage = true, preambleText = preamble).also {
            // Each run gets a fresh simDir (its UUID above) that otherwise
            // never gets deleted (PLAN.md §4 M5b 第 1 輪冷讀 item 4) - clean it
            // up once the run is over, whichever way it ends (normal exit,
            // Stop, or never having started a process at all). Best-effort:
            // a failed cleanup must not affect the run's own reported result.
            it.addProcessListener(
                object : ProcessListener {
                    override fun processTerminated(event: ProcessEvent) {
                        FileUtil.delete(simDir.toFile())
                    }
                },
            )
        }
    }

    /**
     * Returns (a function building the full iverilog argv given the `-o`
     * target - kept before the sources/`-c` command file below, though that
     * only actually matters when sources are listed directly on the command
     * line; `-c` mode's order doesn't matter there (reviewer 實測, PLAN.md
     * §4 M5b 第 1 輪冷讀 item 7, superseding M5 開工前偵察 2's more sweeping
     * "`-o` 一定要在來源之前")), the diagnostics to print, and whether they're blocking (a
     * [FilelistParser] error such as a missing file or an include cycle -
     * spec 3 only names those, not [dev.rtlume.run.filelist.IverilogArgs]'s
     * own "value has whitespace" diagnostics, which just mean one argument
     * was dropped and compilation may still otherwise succeed).
     */
    private fun buildCompileArgs(
        workingDirectory: Path,
        simDir: Path,
    ): Triple<(Path) -> List<String>, List<FilelistDiagnostic>, Boolean> {
        val extraIverilogArgs = if (configuration.extraIverilogArgs.isNotBlank()) {
            ParametersListUtil.parse(configuration.extraIverilogArgs)
        } else {
            emptyList()
        }

        fun commonArgs(out: Path): MutableList<String> {
            val args = mutableListOf("-o", out.toString())
            if (configuration.enableSv2012) args += "-g2012"
            if (configuration.topModule.isNotBlank()) args += listOf("-s", configuration.topModule)
            args += extraIverilogArgs
            return args
        }

        if (configuration.filelistPath.isNotBlank()) {
            // A missing file is reported as a FilelistParser diagnostic
            // (returning null here), but any other IOException while
            // reading one - e.g. a permission error - must not escape
            // startProcess() raw (PLAN.md §4 M5b 第 1 輪冷讀 item 6): callers
            // of RunProfileState.execute() only expect ExecutionException.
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
            val filelist = parser.parse(Path.of(configuration.filelistPath))
            if (filelist.diagnostics.isNotEmpty()) {
                return Triple({ emptyList() }, filelist.diagnostics, true)
            }

            val iverilogArgs = toIverilogArgs(filelist)
            val cmdFile = simDir.resolve("iverilog.cmd")
            writeIverilogCommandFile(iverilogArgs.lines, cmdFile)

            val diagnostics = iverilogArgs.diagnostics
            val build: (Path) -> List<String> = { out -> commonArgs(out) + listOf("-c", cmdFile.toString()) }
            return Triple(build, diagnostics, false)
        }

        val build: (Path) -> List<String> = { out -> commonArgs(out) + configuration.sourceFiles }
        return Triple(build, emptyList(), false)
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
