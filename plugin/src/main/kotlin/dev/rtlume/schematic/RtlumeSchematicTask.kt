package dev.rtlume.schematic

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.lsp.RtlumeLspNotifications
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectPaths
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.run.filelist.Filelist
import dev.rtlume.run.iverilog.parseFilelistOrNull
import dev.rtlume.run.iverilog.resolveBuildFilelist
import dev.rtlume.run.verilator.sanitizeDirSegment
import dev.rtlume.run.yosys.RtlumeYosysPathResolver
import dev.rtlume.schematic.view.RtlumeDiagram
import dev.rtlume.schematic.view.RtlumeDiagramFile
import dev.rtlume.schematic.view.currentDotPalette
import dev.rtlume.trace.RtlumeSignalTraceAction
import java.nio.file.InvalidPathException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

private val LOG = Logger.getInstance(SchematicTask::class.java)

/**
 * PLAN.md M23 E2a: entry point of Show Schematic / Show State Machines. Call it on the EDT.
 *
 * Order (as in M18): snapshot the settings, trust, the build file checks that need no disk, the per-project flag,
 * then the background [SchematicTask]. A second call while one runs returns silently (same as M18). Only a build
 * file is accepted (D5); every other source ends in the "needs a build file" notification.
 *
 * [start] is for tests only: it receives the task instead of [ProgressManager.run].
 */
fun showDiagram(
    project: Project,
    top: String,
    mode: SchematicMode,
    start: (Task.Backgroundable) -> Unit = { ProgressManager.getInstance().run(it) },
) {
    ApplicationManager.getApplication().assertIsDispatchThread()
    val settings = RtlumeProjectSettings.getInstance(project)
    val source = settings.compilationSource
    val buildFile = settings.buildFile
    val palette = currentDotPalette()

    if (!TrustedProjects.isProjectTrusted(project)) {
        LOG.warn("Show diagram refused: project is not trusted")
        RtlumeLspNotifications.notifySchematicUntrusted(project)
        return
    }

    val buildFilePath = buildFilePathOrNull(project, source, buildFile)
    if (buildFilePath == null) {
        RtlumeLspNotifications.notifySchematicNeedsBuildFile(project)
        return
    }

    val state = RtlumeSchematicState.getInstance(project)
    if (!state.running.compareAndSet(false, true)) return
    try {
        start(SchematicTask(project, top, mode, buildFilePath, palette))
    } catch (t: Throwable) {
        // The task never started, so its onFinished() will not clear the flag.
        state.running.set(false)
        throw t
    }
}

/**
 * The absolute build file path, or null when this is not a build file setup: another compilation source, a blank
 * value, or a relative value with no usable project root. Touches no disk (EDT).
 */
internal fun buildFilePathOrNull(project: Project, source: RtlumeCompilationSource, buildFile: String): Path? =
    resolveSchematicBuildFile({ RtlumeProjectPaths.projectRoot(project)?.toNioPath() }, source, buildFile)

/**
 * [buildFilePathOrNull] without a [Project]. [root] is only called for a relative value (an absolute one does not
 * need it). A root without a nio path (light test fixture) and an invalid path both give null.
 */
internal fun resolveSchematicBuildFile(root: () -> Path?, source: RtlumeCompilationSource, buildFile: String): Path? {
    if (source != RtlumeCompilationSource.BUILD_FILE || buildFile.isBlank()) return null
    return try {
        val rootPath = if (Path.of(buildFile).isAbsolute) {
            null
        } else {
            try {
                root()
            } catch (e: UnsupportedOperationException) {
                null
            }
        }
        resolveBuildFilelist(rootPath, buildFile).takeIf { it.isAbsolute }
    } catch (e: InvalidPathException) {
        null
    }
}

/** `<systemDir>/rtlume/schematic/<sanitized project location hash>/<id>.json`: where yosys writes the netlist. */
internal fun schematicJsonPath(systemDir: Path, projectLocationHash: String, id: UUID = UUID.randomUUID()): Path =
    systemDir.resolve("rtlume").resolve("schematic").resolve(sanitizeDirSegment(projectLocationHash)).resolve("$id.json")

/** Per-project "a diagram is being generated" flag. */
@Service(Service.Level.PROJECT)
class RtlumeSchematicState {
    internal val running = AtomicBoolean(false)

    companion object {
        fun getInstance(project: Project): RtlumeSchematicState = project.service()
    }
}

/** What [SchematicTask.run] produced. A cancel produces nothing: it is a [ProcessCanceledException]. */
internal sealed class SchematicTaskResult {
    class Ran(val result: SchematicRunResult) : SchematicTaskResult()

    /** Missing or unparsable build file, or one without source files. */
    data object NeedsBuildFile : SchematicTaskResult()

    /** [displayName] is `yosys` or `Graphviz dot`. */
    class ToolNotFound(val displayName: String, val configuredPath: String) : SchematicTaskResult()
}

/**
 * Takes its settings as a snapshot from [showDiagram] and reads none of the project settings itself. The
 * executables are resolved at the start of [run], off the EDT (an empty path searches PATH).
 *
 * [pipeline] is the test seam: it receives the filelist, the working directory (the `.f` directory), the yosys and
 * dot paths and the netlist path; the default is [SchematicRunner.run].
 */
internal class SchematicTask(
    project: Project,
    private val top: String,
    private val mode: SchematicMode,
    private val buildFile: Path,
    private val palette: DotPalette,
    private val pipeline: (Filelist, Path, String, String, Path) -> SchematicRunResult =
        { filelist, workDir, yosysPath, dotPath, jsonPath ->
            SchematicRunner.run(filelist, workDir, yosysPath, dotPath, top, mode, palette, jsonPath)
        },
    /** Called for each new tab file before it is opened; tests select the diagram editor with it. */
    private val prepareFile: (RtlumeDiagramFile) -> Unit = {},
) : Task.Backgroundable(project, titleFor(mode), true) {

    @Volatile internal var result: SchematicTaskResult? = null

    override fun run(indicator: ProgressIndicator) {
        val project = myProject!!
        result = try {
            compute(project)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            // Only a PCE is silent in the progress framework.
            throw RtlumeSignalTraceAction.asProcessCanceled(e)
        } catch (e: Exception) {
            LOG.warn("Show diagram failed unexpectedly", e)
            SchematicTaskResult.Ran(
                SchematicRunResult.Failed("unexpected error: ${e.message ?: e.javaClass.simpleName}"),
            )
        }
    }

    private fun compute(project: Project): SchematicTaskResult {
        val yosys = when (val r = RtlumeYosysPathResolver.resolve()) {
            is RtlumeExecutablePathResolver.Resolution.Found -> r.path
            is RtlumeExecutablePathResolver.Resolution.NotFound -> return SchematicTaskResult.ToolNotFound("yosys", r.configuredPath)
        }
        val dot = when (val r = RtlumeDotPathResolver.resolve()) {
            is RtlumeExecutablePathResolver.Resolution.Found -> r.path
            is RtlumeExecutablePathResolver.Resolution.NotFound -> return SchematicTaskResult.ToolNotFound("Graphviz dot", r.configuredPath)
        }
        if (!Files.isRegularFile(buildFile)) {
            LOG.warn("Show diagram: build file does not exist: $buildFile")
            return SchematicTaskResult.NeedsBuildFile
        }
        val filelist = parseFilelistOrNull(buildFile)
        if (filelist == null) {
            LOG.warn("Show diagram: build file does not parse: $buildFile")
            return SchematicTaskResult.NeedsBuildFile
        }
        if (filelist.files.isEmpty()) {
            LOG.warn("Show diagram: build file lists no source file: $buildFile")
            return SchematicTaskResult.NeedsBuildFile
        }
        val workDir = buildFile.parent ?: return SchematicTaskResult.NeedsBuildFile
        val jsonPath = schematicJsonPath(PathManager.getSystemDir(), project.locationHash)
        return SchematicTaskResult.Ran(pipeline(filelist, workDir, yosys, dot, jsonPath))
    }

    override fun onSuccess() {
        val project = myProject ?: return
        if (project.isDisposed) return
        when (val r = result ?: return) {
            is SchematicTaskResult.NeedsBuildFile -> RtlumeLspNotifications.notifySchematicNeedsBuildFile(project)
            is SchematicTaskResult.ToolNotFound -> {
                LOG.warn("Show diagram: ${r.displayName} not found (configured: '${r.configuredPath}')")
                RtlumeLspNotifications.notifyGenerateToolNotFound(project, r.displayName, r.configuredPath)
            }
            is SchematicTaskResult.Ran -> when (val o = r.result) {
                is SchematicRunResult.Ok -> openDiagramTabs(project, o.diagrams, prepareFile)
                is SchematicRunResult.NoFsm -> RtlumeLspNotifications.notifySchematicNoFsm(project, top)
                is SchematicRunResult.TooLarge -> RtlumeLspNotifications.notifySchematicTooLarge(project, top, o.cellCount)
                is SchematicRunResult.Failed -> {
                    LOG.warn("Show diagram failed: ${o.message}")
                    RtlumeLspNotifications.notifySchematicFailed(project, o.message, o.stderrTail)
                }
            }
        }
    }

    /** A cancel is silent and leaves the open tabs alone. */
    override fun onCancel() {}

    override fun onFinished() {
        val project = myProject ?: return
        if (project.isDisposed) return
        RtlumeSchematicState.getInstance(project).running.set(false)
    }

    private companion object {
        fun titleFor(mode: SchematicMode): String =
            if (mode == SchematicMode.SCHEMATIC) "Generating schematic" else "Extracting state machines"
    }
}

/**
 * Opens one tab per diagram (EDT). A tab that is already open for the same title (the file name) gets the new
 * diagram through [RtlumeDiagramFile.update] and is focused again; no second tab is opened. Every other diagram
 * becomes a new [RtlumeDiagramFile], passed through [prepareFile] first.
 *
 * This is the single place where tabs are opened; M23 E2b hooks the theme regeneration in here.
 */
internal fun openDiagramTabs(
    project: Project,
    diagrams: List<RtlumeDiagram>,
    prepareFile: (RtlumeDiagramFile) -> Unit = {},
) {
    ApplicationManager.getApplication().assertIsDispatchThread()
    val manager = FileEditorManager.getInstance(project)
    for (d in diagrams) {
        val open = manager.openFiles.filterIsInstance<RtlumeDiagramFile>().firstOrNull { it.name == d.title }
        val file = if (open != null) {
            open.update(d)
            open
        } else {
            RtlumeDiagramFile(d).also(prepareFile)
        }
        // searchForOpen: a tab already open in another split is focused, not opened a second time.
        manager.openFile(file, true, true)
    }
}
