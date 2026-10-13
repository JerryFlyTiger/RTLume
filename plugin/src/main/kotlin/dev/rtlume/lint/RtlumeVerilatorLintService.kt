package dev.rtlume.lint

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.ProgressIndicatorUtils
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.openapi.vfs.toNioPathOrNull
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.exec.RtlumeStdinProcessRunner
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectPaths
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.run.iverilog.parseFilelistOrNull
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Runs `verilator --lint-only` for the project's build filelist (PLAN.md M11
 * D3, 「M11-C 切法」C1a/C1b).
 *
 * Caching (M11 E1/E2): one entry, keyed by executable + args + working directory +
 * the VFS change count. Messages, completed ConfigProblems and timeouts (negative
 * cache, [lint] returns null without rerunning) are cached; start failures and
 * cancellations are not.
 *
 * Single flight (E3 revised): at most one verilator process at a time, and the run
 * is not tied to any caller's indicator. Each run happens on a pooled thread under its
 * own indicator, so a caller that is canceled (the daemon cancels on every keystroke)
 * only stops waiting: [lint] throws [ProcessCanceledException], the run finishes and
 * its result is cached. A call with the same key joins the running one. A call with
 * another key supersedes it: the old run's indicator is canceled, the old run's waiters
 * get null, and the new run starts only after the old one has finished.
 *
 * Change count (E4): bumped once per VFS event batch that touches an HDL file or a
 * directory; the daemon is restarted when lint is enabled.
 *
 * [lint] blocks for up to [timeoutMs]; call it from a background thread, never
 * the EDT. It returns null only on timeout (cached), when the run was superseded or
 * the service disposed, or when the run threw an unexpected exception (logged).
 * A canceled caller gets a [ProcessCanceledException].
 * Only stderr is parsed (stdout is ignored, M11 D3).
 */
@Service(Service.Level.PROJECT)
class RtlumeVerilatorLintService(private val project: Project) : Disposable {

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

    private data class Key(
        val executable: String,
        val args: List<String>,
        val workDir: String?,
        val generation: Long,
    )

    /** What a run hands to its waiters. [Canceled] (superseded or disposed) means null. */
    private sealed interface RunResult {
        data class Done(val outcome: Outcome?) : RunResult
        data object Canceled : RunResult
    }

    private class InFlight(val key: Key) {
        val future = CompletableFuture<RunResult>()
        val indicator = EmptyProgressIndicator()
    }

    private val changeCount = AtomicLong()
    private val stateLock = Any()
    private var cachedKey: Key? = null
    private var cachedOutcome: Outcome? = null
    private var inFlight: InFlight? = null

    /** Files and directories the last [lint] read its inputs from (normalized absolute paths). */
    @Volatile private var inputFiles: Set<String> = emptySet()
    @Volatile private var inputDirs: Set<String> = emptySet()

    init {
        project.messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    if (project.isDisposed) return
                    if (events.none { isRelevant(it) }) return
                    changeCount.incrementAndGet()
                    if (RtlumeProjectSettings.getInstance(project).verilatorLintEnabled) {
                        DaemonCodeAnalyzer.getInstance(project).restart("RtlumeVerilatorLintService: HDL file or directory changed")
                    }
                }
            },
        )
    }

    override fun dispose() {
        synchronized(stateLock) { inFlight }?.indicator?.cancel()
    }

    /** Test seam: the VFS change count. */
    internal fun changeCountForTest(): Long = changeCount.get()

    /** Test seam: forget the cached entry (light project services are shared between tests). */
    internal fun clearCacheForTest() {
        val running = synchronized(stateLock) { inFlight }
        running?.indicator?.cancel()
        try {
            running?.future?.get(30, TimeUnit.SECONDS)
        } catch (e: Exception) {
            LOG.warn("in-flight verilator run did not finish: $e")
        }
        synchronized(stateLock) {
            cachedKey = null
            cachedOutcome = null
        }
    }

    private fun isRelevant(event: VFileEvent): Boolean {
        val byName = when (event) {
            is VFileContentChangeEvent -> relevant(event.file.name, event.file.isDirectory)
            is VFileCreateEvent -> relevant(event.childName, event.isDirectory)
            is VFileDeleteEvent -> relevant(event.file.name, event.file.isDirectory)
            is VFileMoveEvent -> relevant(event.file.name, event.file.isDirectory)
            is VFileCopyEvent -> relevant(event.newChildName, event.file.isDirectory)
            is VFilePropertyChangeEvent ->
                event.propertyName == VirtualFile.PROP_NAME &&
                    (relevant(event.oldValue as? String, event.file.isDirectory) ||
                        relevant(event.newValue as? String, event.file.isDirectory))
            else -> false
        }
        if (byName) return true
        val files = inputFiles
        val dirs = inputDirs
        if (files.isEmpty() && dirs.isEmpty()) return false // nothing tracked yet: skip the per-event path resolution
        val paths = when (event) {
            is VFileMoveEvent -> listOf(event.oldPath, event.newPath)
            is VFilePropertyChangeEvent -> if (event.propertyName == VirtualFile.PROP_NAME) listOf(event.oldPath, event.newPath) else emptyList()
            else -> listOf(event.path)
        }
        return paths.any { raw ->
            val p = normalizeOrNull(raw) ?: return@any false
            p in files || Path.of(p).parent?.toString()?.let { it in dirs } == true
        }
    }

    private fun normalizeOrNull(raw: String): String? =
        try { Path.of(raw).toAbsolutePath().normalize().toString() } catch (e: InvalidPathException) { null }

    private fun relevant(name: String?, isDirectory: Boolean): Boolean =
        isDirectory || (name != null && name.substringAfterLast('.', "").lowercase() in HDL_EXTENSIONS)

    /** Timeout for one verilator run; a test seam. */
    internal var timeoutMs: Int = DEFAULT_TIMEOUT_MS

    /** The project root on disk; a test seam (a light fixture's `temp:` root has no nio path). */
    internal var projectRootProvider: () -> Path? =
        { RtlumeProjectPaths.projectRoot(project)?.toNioPathOrNull() }

    /**
     * @return the outcome, or null on timeout (cached) or when the run was superseded or the service disposed.
     * An unexpected exception while running is logged and also yields null.
     * @throws ProcessCanceledException when the calling thread's indicator is canceled; the run carries on.
     */
    fun lint(): Outcome? {
        ApplicationManager.getApplication().assertIsNonDispatchThread()

        // Read before the filelist: a change while we read bumps the count, so the next call misses.
        val generation = changeCount.get()
        val settings = RtlumeProjectSettings.getInstance(project)
        val enabled = settings.verilatorLintEnabled
        val source = settings.compilationSource
        val buildFile = settings.buildFile
        val defines = settings.defines
        if (!enabled) return Outcome.Disabled
        if (source != RtlumeCompilationSource.BUILD_FILE) return Outcome.NeedsBuildFile
        if (buildFile.isBlank()) return Outcome.NeedsBuildFile

        val root = projectRootProvider()
        var filelistPath = ""
        val filelist = try {
            val configured = Path.of(buildFile)
            val path = if (configured.isAbsolute) {
                configured.normalize()
            } else {
                (root ?: return Outcome.Skipped("project root unknown, cannot resolve build file: $buildFile"))
                    .resolve(configured).normalize()
            }
            filelistPath = path.toString()
            if (!Files.isRegularFile(path)) return Outcome.Skipped("build file does not exist: $path")
            parseFilelistOrNull(path) ?: return Outcome.Skipped("build file could not be parsed: $path")
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            return Outcome.Skipped("build file could not be read: ${e.message}")
        }
        inputFiles = (filelist.files + filelist.libfiles).mapNotNull { normalizeOrNull(it) }.toSet() + filelistPath
        inputDirs = (filelist.incdirs + filelist.libdirs).mapNotNull { normalizeOrNull(it) }.toSet()
        if (filelist.files.isEmpty()) return Outcome.Skipped("build file lists no source files")

        val executable = when (val resolution = RtlumeVerilatorPathResolver.resolve()) {
            is RtlumeExecutablePathResolver.Resolution.NotFound -> return Outcome.NotFound(resolution.configuredPath)
            is RtlumeExecutablePathResolver.Resolution.Found -> resolution.path
        }

        val args = verilatorLintArgs(filelist, defines)

        val key = Key(executable, args, root?.toString(), generation)
        val run: InFlight
        var previous: InFlight? = null
        var start = false
        synchronized(stateLock) {
            if (cachedKey == key) return cachedOutcome
            val running = inFlight
            if (running != null && running.key == key) {
                run = running
            } else {
                previous = running
                running?.indicator?.cancel() // stale: its result no longer matters
                run = InFlight(key)
                inFlight = run
                start = true
            }
        }
        if (start) {
            val before = previous
            try {
                ApplicationManager.getApplication().executeOnPooledThread { execute(run, before, executable, args, root) }
            } catch (t: Throwable) {
                finish(run, RunResult.Canceled)
                throw t
            }
        }
        return when (val result = ProgressIndicatorUtils.awaitWithCheckCanceled(run.future)) {
            is RunResult.Done -> result.outcome
            RunResult.Canceled -> null
        }
    }

    private fun finish(run: InFlight, result: RunResult) {
        synchronized(stateLock) { if (inFlight === run) inFlight = null }
        run.future.complete(result)
    }

    /** Pooled-thread body of one run: waits for the superseded run, runs verilator, caches, always [finish]es. */
    private fun execute(run: InFlight, previous: InFlight?, executable: String, args: List<String>, root: Path?) {
        var result: RunResult = RunResult.Canceled
        try {
            previous?.future?.join()
            if (run.indicator.isCanceled) return
            var ran: Pair<Outcome?, Boolean>? = null
            ProgressManager.getInstance().runProcess({ ran = runVerilator(executable, args, root) }, run.indicator)
            val (outcome, cacheable) = ran ?: return
            if (cacheable) {
                synchronized(stateLock) {
                    cachedKey = run.key
                    cachedOutcome = outcome
                }
            }
            result = RunResult.Done(outcome)
        } catch (e: ProcessCanceledException) {
            // run.indicator was canceled: superseded or disposed.
        } catch (e: Throwable) {
            LOG.warn("verilator run failed", e)
        } finally {
            finish(run, result)
        }
    }

    /**
     * @return the outcome and whether it may be cached, or null when canceled.
     * A timeout is (null, true).
     */
    private fun runVerilator(executable: String, args: List<String>, root: Path?): Pair<Outcome?, Boolean>? {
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
            return Outcome.ConfigProblem("failed to start verilator: ${e.message}") to false
        }
        if (output.isCancelled) return null
        if (output.isTimeout) return null to true

        val messages = RtlumeVerilatorOutputParser.parse(output.stderr)
        if (output.exitCode != 0 && messages.none { it.isError && it.path != null }) {
            val firstError = messages.firstOrNull { it.isError }
            if (firstError == null) {
                // Perl / loader errors, segfaults etc. are not `%` lines; keep them in the log.
                val head = output.stderr.lineSequence().filter { it.isNotBlank() }.take(5).joinToString("\n")
                LOG.info("verilator exited with code ${output.exitCode}, stderr head:\n$head")
            }
            val text = firstError?.text ?: "verilator exited with code ${output.exitCode}"
            return Outcome.ConfigProblem(text) to true
        }
        return Outcome.Messages(messages) to true
    }

    companion object {
        internal const val DEFAULT_TIMEOUT_MS = 20_000
        private val HDL_EXTENSIONS = setOf("v", "vh", "sv", "svh", "f", "vc", "inc")
        private val LOG = Logger.getInstance(RtlumeVerilatorLintService::class.java)

        fun getInstance(project: Project): RtlumeVerilatorLintService = project.service()
    }
}
