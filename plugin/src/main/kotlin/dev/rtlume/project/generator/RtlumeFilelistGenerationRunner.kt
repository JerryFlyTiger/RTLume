package dev.rtlume.project.generator

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import dev.rtlume.exec.RtlumeStdinProcessRunner
import dev.rtlume.run.verilator.sanitizeDirSegment
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException

/** Result of one Bender / FuseSoC run (PLAN.md §4 M18 B2). */
sealed class RtlumeGenerationOutcome {
    /** [command] is the one-line executable + arguments for the `.f` header. */
    data class Converted(val list: GeneratedFilelist, val command: String) : RtlumeGenerationOutcome()

    /** [message] is one sentence for the user; [stderrTail] is the last 20 stderr lines (empty if none). */
    data class Failed(val message: String, val stderrTail: List<String>) : RtlumeGenerationOutcome()

    data object Cancelled : RtlumeGenerationOutcome()
}

/**
 * Runs `bender script flist-plus` / `fusesoc run --setup` and converts their output (PLAN.md §4 M18
 * G1, G6, G7, G8). Blocking: call from a background thread. Executable and arguments come from the
 * caller; this object reads no settings.
 */
object RtlumeFilelistGenerationRunner {
    const val TIMEOUT_MS = 300_000

    private const val STDERR_TAIL_LINES = 20
    private const val EDAM_SUFFIX = ".eda.yml"
    private val LOG = Logger.getInstance(RtlumeFilelistGenerationRunner::class.java)

    fun runBender(
        executable: String,
        root: Path,
        targets: List<String>,
        timeoutMs: Int = TIMEOUT_MS,
    ): RtlumeGenerationOutcome {
        // A blank target would become `-t ""`; the settings UI filters them too, this is the second line. Targets are trimmed first, then blanks dropped, then checked for '-'.
        val cleanTargets = targets.map { it.trim() }.filter { it.isNotEmpty() }
        cleanTargets.firstOrNull { it.startsWith("-") }?.let {
            return fail("bender target must not start with '-': $it")
        }
        val args = buildList {
            add("-d"); add(root.toString()); add("script"); add("flist-plus")
            for (t in cleanTargets) { add("-t"); add(t) }
        }
        val output = when (val r = execute("bender", executable, args, root, timeoutMs)) {
            is Step.Done -> r.output
            is Step.Stop -> return r.outcome
        }
        val tail = stderrTail(output.stderr)
        val list = try {
            BenderFlistConverter.convert(output.stdout, root)
        } catch (e: GeneratedFilelistException) {
            return RtlumeGenerationOutcome.Failed("bender output could not be read: ${e.message}", tail)
        }
        return finish("bender", list, executable, args, tail)
    }

    fun runFusesoc(
        executable: String,
        root: Path,
        core: String,
        target: String,
        workRoot: Path,
        timeoutMs: Int = TIMEOUT_MS,
    ): RtlumeGenerationOutcome {
        val coreName = core.trim()
        if (coreName.isEmpty()) return fail("no FuseSoC core (VLNV) configured")
        if (coreName.startsWith("-")) return fail("FuseSoC core must not start with '-': $coreName")
        val targetName = target.trim()
        if (targetName.startsWith("-")) return fail("FuseSoC target must not start with '-': $targetName")

        try {
            Files.createDirectories(workRoot)
            // Only the EDAM files: a failure path that exits 0 without writing must not leave an old one to be read.
            for (old in listEdam(workRoot)) Files.delete(old)
        } catch (e: IOException) {
            return fail("cannot prepare FuseSoC work root $workRoot: ${e.message}")
        }

        val args = buildList {
            add("--cores-root"); add(root.toString())
            add("run"); add("--setup"); add("--no-export")
            add("--tool"); add("icarus")
            if (targetName.isNotEmpty()) { add("--target"); add(targetName) }
            add("--work-root"); add(workRoot.toString())
            add(coreName)
        }
        val output = when (val r = execute("fusesoc", executable, args, root, timeoutMs)) {
            is Step.Done -> r.output
            is Step.Stop -> return r.outcome
        }
        val tail = stderrTail(output.stderr)

        val yaml = try {
            val found = listEdam(workRoot)
            if (found.size != 1) {
                return RtlumeGenerationOutcome.Failed("expected one $EDAM_SUFFIX in $workRoot, found ${found.size}", tail)
            }
            String(Files.readAllBytes(found[0]), StandardCharsets.UTF_8)
        } catch (e: IOException) {
            return RtlumeGenerationOutcome.Failed("cannot read FuseSoC output in $workRoot: ${e.message}", tail)
        }
        val list = try {
            EdamConverter.convert(yaml, workRoot)
        } catch (e: GeneratedFilelistException) {
            return RtlumeGenerationOutcome.Failed("fusesoc output could not be read: ${e.message}", tail)
        }
        return finish("fusesoc", list, executable, args, tail)
    }

    /** Per-project, outside the project tree: `<system>/rtlume/fusesoc/<sanitized locationHash>`. */
    fun fusesocWorkRoot(project: Project): Path = fusesocWorkRoot(PathManager.getSystemDir(), project.locationHash)

    /** Pure: creates nothing. */
    internal fun fusesocWorkRoot(systemDir: Path, locationHash: String): Path =
        systemDir.resolve("rtlume").resolve("fusesoc").resolve(sanitizeDirSegment(locationHash))

    private sealed class Step {
        class Done(val output: ProcessOutput) : Step()
        class Stop(val outcome: RtlumeGenerationOutcome) : Step()
    }

    private fun execute(tool: String, executable: String, args: List<String>, root: Path, timeoutMs: Int): Step {
        val commandLine = GeneralCommandLine(executable)
            .withParameters(args)
            .withCharset(StandardCharsets.UTF_8)
            .withWorkDirectory(root.toFile())
        val output = try {
            RtlumeStdinProcessRunner.run(commandLine, null, timeoutMs)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.warn("$tool failed to start", e)
            return Step.Stop(fail("failed to start $tool: ${e.message}"))
        }
        // Cancelled first: a cancel and a normal exit 0 (FuseSoC finishing) can land in the same 50 ms poll
        // window, and the user's cancel must win over a result they asked to discard.
        if (output.isCancelled) return Step.Stop(RtlumeGenerationOutcome.Cancelled)
        val tail = stderrTail(output.stderr)
        if (output.isTimeout) {
            return Step.Stop(RtlumeGenerationOutcome.Failed("$tool timed out after ${timeoutMs / 1000} s", tail))
        }
        if (output.exitCode != 0) {
            return Step.Stop(RtlumeGenerationOutcome.Failed("$tool exited with code ${output.exitCode}", tail))
        }
        return Step.Done(output)
    }

    private fun finish(
        tool: String,
        list: GeneratedFilelist,
        executable: String,
        args: List<String>,
        tail: List<String>,
    ): RtlumeGenerationOutcome {
        if (list.sources.isEmpty()) {
            return RtlumeGenerationOutcome.Failed("$tool listed no Verilog/SystemVerilog source files", tail)
        }
        return RtlumeGenerationOutcome.Converted(list, (listOf(executable) + args).joinToString(" "))
    }

    private fun listEdam(dir: Path): List<Path> =
        Files.newDirectoryStream(dir).use { s ->
            s.filter { it.fileName.toString().endsWith(EDAM_SUFFIX) && Files.isRegularFile(it) }.sorted()
        }

    private fun stderrTail(stderr: String): List<String> =
        stderr.lines().dropLastWhile { it.isBlank() }.takeLast(STDERR_TAIL_LINES)

    private fun fail(message: String) = RtlumeGenerationOutcome.Failed(message, emptyList())
}
