package dev.rtlume.project.generator

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.WindowManager
import com.intellij.platform.lsp.api.LspClientManager
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import dev.rtlume.lsp.RtlumeLspNotificationState
import dev.rtlume.lsp.RtlumeLspNotifications
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeCompilationSourceSync
import dev.rtlume.project.RtlumeFilelistGenerator
import dev.rtlume.project.RtlumeProjectPaths
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.settings.RtlumeSettings
import dev.rtlume.trace.RtlumeSignalTraceAction
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PLAN.md §4 M18 G2/G4/G5/G8: "Generate Build File" on the Tools menu. Runs Bender or FuseSoC (as chosen in the
 * RTLume project settings) in a background task, writes the result under `.slang/local/builds/` and makes it the
 * project's build file. Refuses in untrusted projects (G5): both tools can execute code from the project.
 *
 * Known limitation (PLAN.md §4 M18): if the project settings page is open while this runs, its Apply writes the page's
 * old build file value back.
 */
class RtlumeGenerateBuildFileAction : DumbAwareAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        if (project == null) {
            e.presentation.isEnabledAndVisible = false
            return
        }
        e.presentation.isVisible = true
        e.presentation.isEnabled = isEnabledFor(project)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val settings = RtlumeProjectSettings.getInstance(project)
        val tool = settings.filelistGenerator
        if (tool == RtlumeFilelistGenerator.NONE) return
        val targets = settings.benderTargets.toList()
        val core = settings.fusesocCore
        val target = settings.fusesocTarget
        // Only the configured path is read here (EDT); resolving it may search PATH, which GenerateTask.run does.
        val appSettings = RtlumeSettings.getInstance()
        val configuredPath = if (tool == RtlumeFilelistGenerator.BENDER) appSettings.benderPath else appSettings.fusesocPath

        if (!TrustedProjects.isProjectTrusted(project)) {
            LOG.warn("Generate Build File refused: project is not trusted")
            RtlumeLspNotifications.notifyGenerateBuildFileUntrusted(project, displayName(tool))
            return
        }

        val root = RtlumeProjectPaths.projectRoot(project)?.toNioPath()
        if (root == null) {
            LOG.warn("Generate Build File: project has no root directory")
            return
        }

        if (!RtlumeGenerateBuildFileState.getInstance(project).running.compareAndSet(false, true)) return
        try {
            ProgressManager.getInstance().run(GenerateTask(project, tool, configuredPath, root, targets, core, target))
        } catch (t: Throwable) {
            // The task never started, so its onFinished() will not clear the flag.
            RtlumeGenerateBuildFileState.getInstance(project).running.set(false)
            throw t
        }
    }

    companion object {
        private val LOG = Logger.getInstance(RtlumeGenerateBuildFileAction::class.java)

        /** Tool name as shown in notifications. */
        internal fun displayName(tool: RtlumeFilelistGenerator): String =
            when (tool) {
                RtlumeFilelistGenerator.BENDER -> "Bender"
                RtlumeFilelistGenerator.FUSESOC -> "FuseSoC"
                RtlumeFilelistGenerator.NONE -> error("no generator selected")
            }

        /** Enabled rule for a project, free of action infrastructure so tests can call it directly. */
        internal fun isEnabledFor(project: Project): Boolean =
            RtlumeProjectSettings.getInstance(project).filelistGenerator != RtlumeFilelistGenerator.NONE &&
                !RtlumeGenerateBuildFileState.getInstance(project).running.get()
    }
}

/**
 * Per-project "a generation is running" flag. FuseSoC's work root is wiped on every run, so two concurrent runs
 * would trample each other.
 */
@Service(Service.Level.PROJECT)
class RtlumeGenerateBuildFileState {
    internal val running = AtomicBoolean(false)

    companion object {
        fun getInstance(project: Project): RtlumeGenerateBuildFileState = project.service()
    }
}

/** What [GenerateTask.run] produced: the written file, or the runner's non-converted outcome. */
internal sealed class GenerateResult {
    class Written(val file: VirtualFile, val list: GeneratedFilelist) : GenerateResult()
    class Ended(val outcome: RtlumeGenerationOutcome) : GenerateResult()
    /** The bender / fusesoc executable could not be resolved; [configuredPath] is the (possibly empty) configured value. */
    class ExecutableNotFound(val configuredPath: String) : GenerateResult()
}

/**
 * Takes a snapshot of the settings from the action (including the configured executable path); reads none itself.
 * The executable is resolved at the start of [run], off the EDT, because an empty path searches PATH.
 */
internal class GenerateTask(
    project: Project,
    private val tool: RtlumeFilelistGenerator,
    private val configuredPath: String,
    private val root: Path,
    private val targets: List<String>,
    private val core: String,
    private val target: String,
) : Task.Backgroundable(project, titleFor(tool), true) {

    @Volatile internal var result: GenerateResult? = null

    override fun run(indicator: ProgressIndicator) {
        val project = myProject!!
        val resolved = if (tool == RtlumeFilelistGenerator.BENDER) {
            RtlumeBenderPathResolver.resolve(configuredPath)
        } else {
            RtlumeFusesocPathResolver.resolve(configuredPath)
        }
        val executable = when (val resolution = resolved) {
            is RtlumeExecutablePathResolver.Resolution.Found -> resolution.path
            is RtlumeExecutablePathResolver.Resolution.NotFound -> {
                result = GenerateResult.ExecutableNotFound(resolution.configuredPath)
                return
            }
        }
        result = try {
            val outcome = when (tool) {
                RtlumeFilelistGenerator.BENDER ->
                    RtlumeFilelistGenerationRunner.runBender(executable, root, targets)
                else ->
                    RtlumeFilelistGenerationRunner.runFusesoc(
                        executable, root, core, target, RtlumeFilelistGenerationRunner.fusesocWorkRoot(project),
                    )
            }
            if (tool == RtlumeFilelistGenerator.BENDER) {
                // Make the Bender.lock / .bender/ that bender wrote visible to the VFS.
                RtlumeProjectPaths.projectRoot(project)?.refresh(true, false)
            }
            if (outcome is RtlumeGenerationOutcome.Converted) {
                try {
                    // write() takes a write action itself, so no read action may be held here.
                    GenerateResult.Written(RtlumeGeneratedFilelistWriter.write(project, tool, outcome), outcome.list)
                } catch (e: GeneratedFilelistException) {
                    GenerateResult.Ended(RtlumeGenerationOutcome.Failed(e.message ?: "cannot write build file", emptyList()))
                } catch (e: IOException) {
                    GenerateResult.Ended(RtlumeGenerationOutcome.Failed("cannot write build file: ${e.message}", emptyList()))
                }
            } else {
                GenerateResult.Ended(outcome)
            }
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            // G8: only a PCE is silent in the progress framework.
            throw RtlumeSignalTraceAction.asProcessCanceled(e)
        } catch (e: Exception) {
            LOG.warn("Generate Build File failed unexpectedly", e)
            GenerateResult.Ended(RtlumeGenerationOutcome.Failed("unexpected error: ${e.message ?: e.javaClass.simpleName}", emptyList()))
        }
    }

    override fun onSuccess() {
        val project = myProject ?: return
        if (project.isDisposed) return
        when (val r = result ?: return) {
            is GenerateResult.Written -> applyGenerated(project, r)
            is GenerateResult.ExecutableNotFound -> {
                LOG.warn("Generate Build File: $tool executable not found (configured: '${r.configuredPath}')")
                RtlumeLspNotifications.notifyGenerateToolNotFound(project, RtlumeGenerateBuildFileAction.displayName(tool), r.configuredPath)
            }
            is GenerateResult.Ended -> when (val o = r.outcome) {
                is RtlumeGenerationOutcome.Failed -> {
                    LOG.warn("Generate Build File failed: ${o.message}")
                    RtlumeLspNotifications.notifyGenerateBuildFileFailed(project, o.message, o.stderrTail)
                }
                // G8: no notification when the user cancelled.
                is RtlumeGenerationOutcome.Cancelled, is RtlumeGenerationOutcome.Converted -> {}
            }
        }
    }

    override fun onCancel() {}

    override fun onFinished() {
        val project = myProject ?: return
        if (project.isDisposed) return
        RtlumeGenerateBuildFileState.getInstance(project).running.set(false)
    }

    private fun applyGenerated(project: Project, r: GenerateResult.Written) {
        val settings = RtlumeProjectSettings.getInstance(project)
        val stored = RtlumeProjectPaths.toStoredPath(project, r.file.path)
        settings.buildFile = stored
        settings.compilationSource = RtlumeCompilationSource.BUILD_FILE
        RtlumeLspNotificationState.getInstance(project).reset()

        // Re-send even when the path did not change: the content did, and the server may not see a watched-files event.
        // onApply uses sendRequestSync, which must not run on the EDT.
        val clients = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)
        ApplicationManager.getApplication().executeOnPooledThread {
            for (client in clients) {
                try {
                    RtlumeCompilationSourceSync.onApply(project, client)
                } catch (e: ProcessCanceledException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("RtlumeCompilationSourceSync.onApply failed", e)
                }
            }
        }
        if (settings.verilatorLintEnabled) {
            DaemonCodeAnalyzer.getInstance(project).restart("RtlumeGenerateBuildFileAction: build file generated")
        }
        WindowManager.getInstance().getStatusBar(project)?.info =
            "Build file generated: $stored (${r.list.sources.size} sources, ${r.list.skipped.size} skipped)"
    }

    private companion object {
        private val LOG = Logger.getInstance(GenerateTask::class.java)

        fun titleFor(tool: RtlumeFilelistGenerator): String =
            "Generating build file with ${RtlumeGenerateBuildFileAction.displayName(tool)}"
    }
}
