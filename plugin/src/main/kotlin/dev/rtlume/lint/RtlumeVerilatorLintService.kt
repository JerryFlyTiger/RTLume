package dev.rtlume.lint

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.toNioPathOrNull
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.exec.RtlumeStdinProcessRunner
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectPaths
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.run.iverilog.parseFilelistOrNull
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException

/**
 * Runs `verilator --lint-only` for the project's build filelist (PLAN.md M11
 * D3, 「M11-C 切法」C1a). No caching, no change tracking, no single-flight:
 * those are C1b.
 *
 * [lint] blocks for up to [timeoutMs]; call it from a background thread, never
 * the EDT. Only stderr is parsed (stdout is ignored, M11 D3).
 */
@Service(Service.Level.PROJECT)
class RtlumeVerilatorLintService(private val project: Project) {

    sealed interface Outcome {
        /** The project setting is off. Nothing ran, nothing to report. */
        data object Disabled : Outcome

        /** The executable could not be resolved; [configuredPath] is what the user configured (may be empty). */
        data class NotFound(val configuredPath: String) : Outcome

        /** `compilationSource` is not BUILD_FILE, or BUILD_FILE is selected but `buildFile` is blank. */
        data object NeedsBuildFile : Outcome

        /** BUILD_FILE, but the filelist is missing, unparsable or lists no files, or the project root is unknown and `buildFile` is relative. Log only. */
        data class Skipped(val reason: String) : Outcome

        /** Invalid options / missing files (D4), or verilator could not be started. [text] has no `%Error: ` prefix. */
        data class ConfigProblem(val text: String) : Outcome

        /** Everything the parser found (errors included); the caller filters per D4. */
        data class Messages(val messages: List<RtlumeVerilatorMessage>) : Outcome
    }

    /** Timeout for one verilator run; a test seam. */
    internal var timeoutMs: Int = DEFAULT_TIMEOUT_MS

    /** The project root on disk; a test seam (a light fixture's `temp:` root has no nio path). */
    internal var projectRootProvider: () -> Path? =
        { RtlumeProjectPaths.projectRoot(project)?.toNioPathOrNull() }

    /** @return the outcome, or null only when the run was canceled or timed out (never cache that). */
    fun lint(): Outcome? {
        ApplicationManager.getApplication().assertIsNonDispatchThread()

        val settings = RtlumeProjectSettings.getInstance(project)
        val enabled = settings.verilatorLintEnabled
        val source = settings.compilationSource
        val buildFile = settings.buildFile
        val defines = settings.defines
        if (!enabled) return Outcome.Disabled
        if (source != RtlumeCompilationSource.BUILD_FILE) return Outcome.NeedsBuildFile
        if (buildFile.isBlank()) return Outcome.NeedsBuildFile

        val root = projectRootProvider()
        val filelist = try {
            val configured = Path.of(buildFile)
            val path = if (configured.isAbsolute) {
                configured.normalize()
            } else {
                (root ?: return Outcome.Skipped("project root unknown, cannot resolve build file: $buildFile"))
                    .resolve(configured).normalize()
            }
            if (!Files.isRegularFile(path)) return Outcome.Skipped("build file does not exist: $path")
            parseFilelistOrNull(path) ?: return Outcome.Skipped("build file could not be parsed: $path")
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            return Outcome.Skipped("build file could not be read: ${e.message}")
        }
        if (filelist.files.isEmpty()) return Outcome.Skipped("build file lists no source files")

        val executable = when (val resolution = RtlumeVerilatorPathResolver.resolve()) {
            is RtlumeExecutablePathResolver.Resolution.NotFound -> return Outcome.NotFound(resolution.configuredPath)
            is RtlumeExecutablePathResolver.Resolution.Found -> resolution.path
        }

        val args = verilatorLintArgs(filelist, defines)

        val commandLine = GeneralCommandLine(executable)
            .withParameters(args)
            .withCharset(StandardCharsets.UTF_8)
        root?.let { commandLine.withWorkDirectory(it.toFile()) }

        val output = try {
            RtlumeStdinProcessRunner.run(commandLine, null, timeoutMs)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.warn("verilator failed to start", e)
            return Outcome.ConfigProblem("failed to start verilator: ${e.message}")
        }
        if (output.isTimeout || output.isCancelled) return null

        val messages = RtlumeVerilatorOutputParser.parse(output.stderr)
        if (output.exitCode != 0 && messages.none { it.isError && it.path != null }) {
            val firstError = messages.firstOrNull { it.isError }
            if (firstError == null) {
                // Perl / loader errors, segfaults etc. are not `%` lines; keep them in the log.
                val head = output.stderr.lineSequence().filter { it.isNotBlank() }.take(5).joinToString("\n")
                LOG.info("verilator exited with code ${output.exitCode}, stderr head:\n$head")
            }
            val text = firstError?.text ?: "verilator exited with code ${output.exitCode}"
            return Outcome.ConfigProblem(text)
        }
        return Outcome.Messages(messages)
    }

    companion object {
        internal const val DEFAULT_TIMEOUT_MS = 20_000
        private val LOG = Logger.getInstance(RtlumeVerilatorLintService::class.java)

        fun getInstance(project: Project): RtlumeVerilatorLintService = project.service()
    }
}
