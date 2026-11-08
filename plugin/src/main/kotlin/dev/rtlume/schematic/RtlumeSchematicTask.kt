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

/** What [DiagramBackgroundTask.run] produced. A cancel produces nothing: it is a [ProcessCanceledException]. */
internal sealed class SchematicTaskResult {
    class Ran(val result: SchematicRunResult) : SchematicTaskResult()

    /** Missing or unparsable build file, or one without source files. */
    data object NeedsBuildFile : SchematicTaskResult()

    /** [displayName] is `yosys` or `Graphviz dot`. */
    class ToolNotFound(val displayName: String, val configuredPath: String) : SchematicTaskResult()
}

/** Filelist, working directory (the `.f` directory), yosys path, dot path, netlist path. */
internal typealias SchematicPipeline = (Filelist, Path, String, String, Path) -> SchematicRunResult

internal fun defaultSchematicPipeline(top: String, mode: SchematicMode, palette: DotPalette): SchematicPipeline =
    { filelist, workDir, yosysPath, dotPath, jsonPath ->
        SchematicRunner.run(filelist, workDir, yosysPath, dotPath, top, mode, palette, jsonPath)
    }

/**
 * The background part shared by the manual [SchematicTask] and the theme regeneration [ThemeRegenTask]. Reads no
 * project settings: [buildFile] is a snapshot. The executables are resolved at the start of [run], off the EDT (an
 * empty path searches PATH).
 *
 * [pipeline] is the test seam: it receives the filelist, the working directory (the `.f` directory), the yosys and
 * dot paths and the netlist path; the default is [SchematicRunner.run].
 */
internal abstract class DiagramBackgroundTask(
    project: Project,
    title: String,
    private val buildFile: Path,
    private val pipeline: SchematicPipeline,
) : Task.Backgroundable(project, title, true) {

    @Volatile internal var result: SchematicTaskResult? = null

    override fun run(indicator: ProgressIndicator) {
        val project = myProject!!
        result = guardedSchematicResult { computeSchematicResult(project, buildFile, pipeline) }
    }

    /** A cancel is silent and leaves the open tabs alone. */
    override fun onCancel() {}
}

/**
 * [block] with the catch-all of M18: a cancel stays a [ProcessCanceledException] (a non-PCE [CancellationException]
 * becomes one, only a PCE is silent in the progress framework), any other [Exception] becomes a failure result.
 */
internal fun guardedSchematicResult(block: () -> SchematicTaskResult): SchematicTaskResult =
    try {
        block()
    } catch (e: ProcessCanceledException) {
        throw e
    } catch (e: CancellationException) {
        throw RtlumeSignalTraceAction.asProcessCanceled(e)
    } catch (e: Exception) {
        LOG.warn("Show diagram failed unexpectedly", e)
        SchematicTaskResult.Ran(
            SchematicRunResult.Failed("unexpected error: ${e.message ?: e.javaClass.simpleName}"),
        )
    }

/** Background logic: resolve the tools, re-read the build file and filelist, run [pipeline]. Off the EDT. */
internal fun computeSchematicResult(project: Project, buildFile: Path, pipeline: SchematicPipeline): SchematicTaskResult {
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

/**
 * How a tab regenerates its diagram when the IDE theme switches the dot palette (PLAN.md M23 E2b). The defaults are
 * the real thing; tests replace [paletteSource], [pipelineFor] and [start].
 */
internal class DiagramRegen(
    val top: String,
    val mode: SchematicMode,
    /** The palette the IDE wants now. */
    val paletteSource: () -> DotPalette = { currentDotPalette() },
    val pipelineFor: (DotPalette) -> SchematicPipeline = { defaultSchematicPipeline(top, mode, it) },
    /** Runs the regeneration task; unlike [showDiagram] it never goes through the per-project flag. */
    val start: (Task.Backgroundable) -> Unit = { ProgressManager.getInstance().run(it) },
)

/**
 * Regenerates one open tab after a theme change. It runs as a [Task.Backgroundable] (cancel and project close work
 * through the indicator) but never touches the per-project flag, so it neither waits for nor clears a manual run.
 * Every outcome except success keeps the old diagram: a failure is reported, a cancel is silent. A user cancel leaves
 * the tab on the old palette: the same-palette event is deduplicated. The next theme change switches back to the
 * palette the tab already shows and does nothing; only changing to the wanted palette again (or a manual Show)
 * tries again.
 *
 * [isCurrent] says whether this is still the latest regeneration of the tab; [paletteSource] says which palette the
 * IDE wants now; [base] is the tab's diagram when the regeneration started. A result that is superseded, that was
 * drawn in another palette, or that finds the tab's diagram replaced since (a manual Show, which does not bump the
 * generation) is dropped without a word, a failure included.
 */
internal class ThemeRegenTask(
    project: Project,
    private val file: RtlumeDiagramFile,
    private val top: String,
    private val base: RtlumeDiagram,
    buildFile: Path,
    private val paletteSource: () -> DotPalette,
    private val isCurrent: () -> Boolean,
    pipeline: SchematicPipeline,
) : DiagramBackgroundTask(project, "Regenerating diagram", buildFile, pipeline) {

    override fun onSuccess() {
        val project = myProject ?: return
        if (project.isDisposed) return
        if (!isCurrent()) return
        if (file.diagram !== base) return
        when (val r = result ?: return) {
            is SchematicTaskResult.NeedsBuildFile -> RtlumeLspNotifications.notifySchematicNeedsBuildFile(project)
            is SchematicTaskResult.ToolNotFound ->
                RtlumeLspNotifications.notifyGenerateToolNotFound(project, r.displayName, r.configuredPath)
            is SchematicTaskResult.Ran -> when (val o = r.result) {
                is SchematicRunResult.Ok -> {
                    val d = o.diagrams.firstOrNull { it.title == file.name }
                    if (d == null) {
                        RtlumeLspNotifications.notifySchematicFailed(
                            project,
                            "the regenerated result has no diagram named '${file.name}'; the old one is kept",
                            emptyList(),
                        )
                    } else if (d.palette == paletteSource()) {
                        file.update(d)
                    }
                }
                is SchematicRunResult.NoFsm -> RtlumeLspNotifications.notifySchematicFailed(
                    project,
                    "the regenerated result has no state machine named '${file.name}'; the old diagram is kept",
                    emptyList(),
                )
                is SchematicRunResult.TooLarge -> RtlumeLspNotifications.notifySchematicTooLarge(project, top, o.cellCount)
                is SchematicRunResult.Failed -> {
                    LOG.warn("Diagram regeneration failed: ${o.message}")
                    RtlumeLspNotifications.notifySchematicFailed(project, o.message, o.stderrTail)
                }
            }
        }
    }
}

/**
 * Wires [file] to regenerate itself on a theme change. The generation counter lives in this closure, one per file:
 * each event bumps it, and a result that is not from the latest event is dropped.
 *
 * The settings and the filelist are read again each time (the build file may have changed): a setup that is no
 * longer a trusted build file, a result without this file's title (a state machine that went away, `NoFsm`), a
 * failure and an unexpected exception all keep the old diagram and notify.
 *
 * After a failed regeneration the tab stays on the old palette, but [RtlumeDiagramFile.paletteChanged] already
 * recorded the new one: a second event for the same palette is deduplicated away. The next theme change switches back
 * to the palette the tab already shows and does nothing; only changing to the wanted palette again tries again.
 *
 * An event whose palette is the one the tab already shows only bumps the generation (it makes a regeneration in
 * flight stale, and starts none). An untrusted project or a setup without a build file starts no task either, but
 * also bumps the generation, so a regeneration in flight is dropped; each open tab then reports it, so N tabs mean
 * N notifications.
 */
private fun installThemeRegen(project: Project, file: RtlumeDiagramFile, regen: DiagramRegen) {
    var generation = 0
    file.onThemeChanged = onThemeChanged@{ f ->
        val mine = ++generation
        val palette = regen.paletteSource()
        if (f.diagram.palette == palette) return@onThemeChanged
        val settings = RtlumeProjectSettings.getInstance(project)
        if (!TrustedProjects.isProjectTrusted(project)) {
            RtlumeLspNotifications.notifySchematicUntrusted(project)
        } else {
            val buildFile = buildFilePathOrNull(project, settings.compilationSource, settings.buildFile)
            if (buildFile == null) {
                RtlumeLspNotifications.notifySchematicNeedsBuildFile(project)
            } else {
                regen.start(
                    ThemeRegenTask(
                        project, f, regen.top, f.diagram, buildFile, regen.paletteSource, { generation == mine },
                        regen.pipelineFor(palette),
                    ),
                )
            }
        }
    }
}

/**
 * Takes its settings as a snapshot from [showDiagram] and reads none of the project settings itself; see
 * [DiagramBackgroundTask].
 */
internal class SchematicTask(
    project: Project,
    internal val top: String,
    private val mode: SchematicMode,
    buildFile: Path,
    palette: DotPalette,
    pipeline: SchematicPipeline = defaultSchematicPipeline(top, mode, palette),
    /** Called for each new tab file before it is opened; tests select the diagram editor with it. */
    private val prepareFile: (RtlumeDiagramFile) -> Unit = {},
    /** How the tabs this task opens regenerate on a theme change; tests inject seams here. */
    private val regen: DiagramRegen = DiagramRegen(top, mode),
) : DiagramBackgroundTask(project, titleFor(mode), buildFile, pipeline) {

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
                is SchematicRunResult.Ok -> openDiagramTabs(project, o.diagrams, prepareFile, regen)
                is SchematicRunResult.NoFsm -> RtlumeLspNotifications.notifySchematicNoFsm(project, top)
                is SchematicRunResult.TooLarge -> RtlumeLspNotifications.notifySchematicTooLarge(project, top, o.cellCount)
                is SchematicRunResult.Failed -> {
                    LOG.warn("Show diagram failed: ${o.message}")
                    RtlumeLspNotifications.notifySchematicFailed(project, o.message, o.stderrTail)
                }
            }
        }
    }

    /** Only the manual task owns the per-project flag; the theme regeneration ([ThemeRegenTask]) never touches it. */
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
 * This is the single place where tabs are opened and where the theme regeneration is wired ([installThemeRegen]).
 * With a [regen], a new file gets its `onThemeChanged`; a reused file keeps the one it has. If the IDE theme changed
 * while the diagram was being generated (the diagram's palette is not [DiagramRegen.paletteSource]), one
 * regeneration starts right away, through [RtlumeDiagramFile.paletteChanged] so the dedup stays consistent.
 */
internal fun openDiagramTabs(
    project: Project,
    diagrams: List<RtlumeDiagram>,
    prepareFile: (RtlumeDiagramFile) -> Unit = {},
    regen: DiagramRegen? = null,
) {
    ApplicationManager.getApplication().assertIsDispatchThread()
    val manager = FileEditorManager.getInstance(project)
    val files = mutableListOf<RtlumeDiagramFile>()
    for (d in diagrams) {
        val open = manager.openFiles.filterIsInstance<RtlumeDiagramFile>().firstOrNull { it.name == d.title }
        val file = if (open != null) {
            open.update(d)
            open
        } else {
            RtlumeDiagramFile(d).also {
                prepareFile(it)
                if (regen != null) installThemeRegen(project, it, regen)
            }
        }
        // searchForOpen: a tab already open in another split is focused, not opened a second time.
        manager.openFile(file, true, true)
        files += file
    }
    // After every tab is open, so a `start` that throws cannot keep the remaining tabs from opening.
    if (regen != null) {
        for (file in files) {
            val current = regen.paletteSource()
            if (file.diagram.palette != current) file.paletteChanged(current)
        }
    }
}
