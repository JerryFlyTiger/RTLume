package dev.rtlume.schematic

import com.google.gson.JsonObject
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import dev.rtlume.exec.RtlumeStdinProcessRunner
import dev.rtlume.run.filelist.Filelist
import dev.rtlume.run.yosys.TOP_PATTERN
import dev.rtlume.run.yosys.yosysReadCommand
import dev.rtlume.schematic.fsm.FsmDecodeResult
import dev.rtlume.schematic.fsm.FsmDot
import dev.rtlume.schematic.fsm.YosysFsmDecoder
import dev.rtlume.schematic.view.DotLayoutParser
import dev.rtlume.schematic.view.RtlumeDiagram
import dev.rtlume.trace.RtlumeSignalTraceAction
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException

enum class SchematicMode { SCHEMATIC, FSM }

private typealias Runner = (GeneralCommandLine, String?, Int) -> ProcessOutput

/** Outcome of [SchematicRunner.run] (PLAN.md M23 E1). A cancel is not an outcome: it is a [ProcessCanceledException]. */
sealed interface SchematicRunResult {
    /** Schematic: one diagram. FSM: one per machine. */
    data class Ok(val diagrams: List<RtlumeDiagram>) : SchematicRunResult

    /** FSM mode and the module has no `$fsm` cell. */
    data object NoFsm : SchematicRunResult

    data class TooLarge(val cellCount: Int) : SchematicRunResult

    data class Failed(val message: String, val stderrTail: List<String> = emptyList()) : SchematicRunResult
}

/**
 * The whole pipeline, no UI and no Task: yosys `write_json` -> [YosysNetlistParser] -> [SchematicDot] or
 * [YosysFsmDecoder] + [FsmDot] -> `dot -Tsvg` and `dot -Tjson` (both from stdin) -> [DotLayoutParser].
 *
 * Call it on a background thread under the Task's progress indicator ([RtlumeStdinProcessRunner] reads it).
 * The same [workDir] goes to yosysReadCommand, to the yosys process and to [RtlumeDiagram.workDirectory].
 * Only a build file reaches here; the caller (E2) has already turned the other sources into a notification.
 */
object SchematicRunner {

    private val LOG = Logger.getInstance(SchematicRunner::class.java)

    const val YOSYS_TIMEOUT_MS = 300_000
    const val DOT_TIMEOUT_MS = 60_000

    /**
     * A rough fuse, not a guarantee. Gson holds the whole text plus a tree of 12 to 15 times its size (measured on
     * yosys-shaped JSON), and the netlist holds every module below the top, so a small top can still hit this.
     */
    const val MAX_NETLIST_BYTES = 32L * 1024 * 1024
    private const val STDERR_TAIL_LINES = 20

    private class Stop(val result: SchematicRunResult.Failed) : Exception(null, null, false, false)

    /**
     * [jsonPath] is where yosys writes the netlist; it must be absolute, its parent directory is created, and the
     * file is deleted before returning on every path. It must not contain `"` or a control character (it sits
     * inside a quoted `-p` command). [top] must match [TOP_PATTERN]. A netlist over [maxNetlistBytes] is a
     * [SchematicRunResult.Failed].
     *
     * [processRunner] is for tests only (it receives the command line, stdin and timeout in ms); product callers
     * do not pass it.
     *
     * An unexpected exception is thrown as it is; the caller's Task handles it.
     *
     * @throws ProcessCanceledException when the user cancels (also between yosys and dot)
     */
    fun run(
        filelist: Filelist,
        workDir: Path,
        yosysPath: String,
        dotPath: String,
        top: String,
        mode: SchematicMode,
        palette: DotPalette,
        jsonPath: Path,
        yosysTimeoutMs: Int = YOSYS_TIMEOUT_MS,
        dotTimeoutMs: Int = DOT_TIMEOUT_MS,
        maxCells: Int = SchematicDot.DEFAULT_MAX_CELLS,
        maxNetlistBytes: Long = MAX_NETLIST_BYTES,
        processRunner: (GeneralCommandLine, String?, Int) -> ProcessOutput =
            { commandLine, stdin, timeoutMs -> RtlumeStdinProcessRunner.run(commandLine, stdin, timeoutMs) },
    ): SchematicRunResult {
        try {
            return pipeline(
                filelist, workDir, yosysPath, dotPath, top, mode, palette, jsonPath,
                yosysTimeoutMs, dotTimeoutMs, maxCells, maxNetlistBytes, processRunner,
            )
        } catch (e: Stop) {
            return e.result
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw RtlumeSignalTraceAction.asProcessCanceled(e)
        } finally {
            try {
                Files.deleteIfExists(jsonPath)
            } catch (e: IOException) {
                LOG.warn("could not delete $jsonPath", e)
            }
        }
    }

    private fun pipeline(
        filelist: Filelist,
        workDir: Path,
        yosysPath: String,
        dotPath: String,
        top: String,
        mode: SchematicMode,
        palette: DotPalette,
        jsonPath: Path,
        yosysTimeoutMs: Int,
        dotTimeoutMs: Int,
        maxCells: Int,
        maxNetlistBytes: Long,
        runner: Runner,
    ): SchematicRunResult {
        if (!TOP_PATTERN.matches(top)) fail("Top module '$top' is not a plain identifier.")
        if (!jsonPath.isAbsolute) fail("The netlist path is not absolute: $jsonPath")
        val jsonText = jsonPath.toString()
        if (jsonText.any { it == '"' || it.isISOControl() }) {
            fail("The netlist path contains a quote or a control character: $jsonText")
        }
        val read = yosysReadCommand(filelist, workDir, canonicalize = { it.toRealPath() })
        if (read.errors.isNotEmpty()) fail(read.errors.joinToString(" "))

        val tail = if (mode == SchematicMode.SCHEMATIC) {
            listOf("proc", "opt_clean")
        } else {
            listOf("proc", "opt -nosdff -nodffe", "fsm_detect", "fsm_extract")
        }
        val commands = listOf(read.command, "hierarchy -top $top") + tail + "write_json \"$jsonText\""
        val args = buildList {
            add("-Q")
            add("-T")
            for (c in commands) {
                add("-p")
                add(c)
            }
        }

        try {
            jsonPath.parent?.let { Files.createDirectories(it) }
        } catch (e: IOException) {
            fail("could not create the netlist directory: ${e.message}")
        }

        val yosysOut = execute("yosys", yosysPath, args, workDir, null, yosysTimeoutMs, runner)
        // yosys has finished; reading a big file is the next long step.
        ProgressManager.checkCanceled()
        val netlistText = try {
            val size = Files.size(jsonPath)
            if (size > maxNetlistBytes) {
                fail("yosys wrote a netlist of $size bytes, over the limit of $maxNetlistBytes bytes: the hierarchy below this top is too large to load")
            }
            Files.readString(jsonPath)
        } catch (e: IOException) {
            fail("yosys wrote no netlist", stderrTail(yosysOut.stderr))
        }
        val netlist = when (val parsed = YosysNetlistParser.parse(netlistText)) {
            is YosysParseResult.Ok -> parsed.netlist
            is YosysParseResult.Error -> fail("could not read the yosys netlist: ${parsed.message}")
        }
        val module = netlist.module(top) ?: fail("module '$top' is not in the yosys netlist")

        return if (mode == SchematicMode.SCHEMATIC) {
            schematic(module, top, palette, workDir, read.notes, dotPath, dotTimeoutMs, maxCells, runner)
        } else {
            val raw = netlist.rawModule(top) ?: fail("module '$top' is not in the yosys netlist")
            fsm(raw, top, palette, workDir, read.notes, dotPath, dotTimeoutMs, runner)
        }
    }

    private fun schematic(
        module: YosysModule,
        top: String,
        palette: DotPalette,
        workDir: Path,
        readNotes: List<String>,
        dotPath: String,
        dotTimeoutMs: Int,
        maxCells: Int,
        runner: Runner,
    ): SchematicRunResult = when (val r = SchematicDot.generate(module, palette, maxCells)) {
        is SchematicResult.TooLarge -> SchematicRunResult.TooLarge(r.cellCount)
        is SchematicResult.Ok -> SchematicRunResult.Ok(
            listOf(
                diagram("$top schematic", r.graph, readNotes + r.notes, dotPath, dotTimeoutMs, workDir, palette, runner),
            ),
        )
    }

    private fun fsm(
        raw: JsonObject,
        top: String,
        palette: DotPalette,
        workDir: Path,
        readNotes: List<String>,
        dotPath: String,
        dotTimeoutMs: Int,
        runner: Runner,
    ): SchematicRunResult {
        val decoded = YosysFsmDecoder.decode(raw)
        if (decoded.isEmpty()) return SchematicRunResult.NoFsm
        val machines = decoded.filterIsInstance<FsmDecodeResult.Ok>().map { it.machine }
        val errors = decoded.filterIsInstance<FsmDecodeResult.Error>().map { "${it.cellName}: ${it.message}" }
        if (machines.isEmpty()) fail("could not decode the state machines: ${errors.joinToString("; ")}")
        val notes = readNotes + errors
        return SchematicRunResult.Ok(
            machines.map { m ->
                diagram(
                    "$top ${m.name} FSM", FsmDot.generate(m, palette), notes, dotPath, dotTimeoutMs, workDir, palette,
                    runner,
                )
            },
        )
    }

    private fun diagram(
        title: String,
        graph: DotGraph,
        notes: List<String>,
        dotPath: String,
        dotTimeoutMs: Int,
        workDir: Path,
        palette: DotPalette,
        runner: Runner,
    ): RtlumeDiagram {
        val svg = execute("dot", dotPath, listOf("-Tsvg"), workDir, graph.text, dotTimeoutMs, runner).stdout
        val json = execute("dot", dotPath, listOf("-Tjson"), workDir, graph.text, dotTimeoutMs, runner).stdout
        val layout = DotLayoutParser.parse(json, svg)
            ?: fail("could not read the dot layout (Graphviz version may be too old)")
        return RtlumeDiagram(title, svg, layout, graph.nodes, notes, workDir, palette)
    }

    /** Runs one external process; returns only on exit code 0. Order as in M18: cancelled, timeout, exit code. */
    private fun execute(
        tool: String,
        executable: String,
        args: List<String>,
        workDir: Path,
        stdin: String?,
        timeoutMs: Int,
        runner: Runner,
    ): ProcessOutput {
        // A cancel that lands between two processes would otherwise only be noticed by the next process.
        ProgressManager.checkCanceled()
        val commandLine = GeneralCommandLine(executable)
            .withParameters(args)
            .withCharset(StandardCharsets.UTF_8)
            .withWorkDirectory(workDir.toFile())
        val output = try {
            runner(commandLine, stdin, timeoutMs)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.warn("$tool failed to start", e)
            fail("failed to start $tool: ${e.message}")
        }
        // Cancelled first: a cancel and a timeout or a normal exit can land in the same 50 ms poll window, and the
        // user's cancel must win over a result they asked to discard.
        if (output.isCancelled) throw ProcessCanceledException()
        val tail = stderrTail(output.stderr)
        if (output.isTimeout) fail("$tool timed out after ${timeoutMs / 1000} s", tail)
        if (output.exitCode != 0) fail("$tool exited with code ${output.exitCode}", tail)
        return output
    }

    private fun fail(message: String, tail: List<String> = emptyList()): Nothing =
        throw Stop(SchematicRunResult.Failed(message, tail))

    private fun stderrTail(stderr: String): List<String> =
        stderr.lines().dropLastWhile { it.isBlank() }.takeLast(STDERR_TAIL_LINES)
}
