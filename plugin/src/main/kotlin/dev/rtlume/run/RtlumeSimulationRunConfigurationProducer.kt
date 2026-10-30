package dev.rtlume.run

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Ref
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import dev.rtlume.lang.isRtlumeFile
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectPaths
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.run.iverilog.RtlumePortlessModule
import dev.rtlume.run.iverilog.parseFilelistOrNull
import dev.rtlume.run.iverilog.resolveBuildFilelist
import java.nio.file.Path
import kotlin.coroutines.cancellation.CancellationException

/**
 * Right-click "Create Run Configuration..." shared by the iverilog, Verilator
 * and Yosys (synthesis check, not a simulator) types
 * (PLAN.md §4 M5b spec 4, M16-C1): a `.f` file gets a filelist-mode
 * configuration, an RTLume source file (`.sv`/`.svh`/`.v`/`.vh`) gets a
 * single-source-file-mode one, a portless module's name token pins the top
 * module. Subclasses only supply the configuration factory. Follows
 * `plugins/sh`'s `ShRunConfigurationProducer` shape.
 */
abstract class RtlumeSimulationRunConfigurationProducer<T : RtlumeSimulationRunConfiguration> :
    LazyRunConfigurationProducer<T>() {

    override fun setupConfigurationFromContext(
        configuration: T,
        context: ConfigurationContext,
        sourceElement: Ref<PsiElement>,
    ): Boolean {
        val virtualFile = context.location?.virtualFile ?: return false
        val workingDirectory = virtualFile.parent?.path ?: return false

        // M13-3: the gutter icon / caret on a portless module's name token.
        val moduleName = moduleNameAt(context)
        if (moduleName != null && isRtlumeFile(virtualFile)) {
            val filelist = containingBuildFilelist(context, virtualFile)
            if (filelist != null) {
                configuration.filelistPath = filelist.toString()
                configuration.workingDirectory = filelist.parent.toString()
            } else {
                configuration.sourceFiles = mutableListOf(virtualFile.path)
                configuration.workingDirectory = workingDirectory
            }
            configuration.topModule = moduleName
            configuration.name = configurationName(moduleName)
            return true
        }

        if (virtualFile.extension == "f") {
            configuration.filelistPath = virtualFile.path
            configuration.workingDirectory = workingDirectory
            configuration.name = configurationName(virtualFile.name)
            return true
        }

        if (isRtlumeFile(virtualFile)) {
            configuration.sourceFiles = mutableListOf(virtualFile.path)
            configuration.workingDirectory = workingDirectory
            configuration.name = configurationName(virtualFile.name)
            return true
        }

        return false
    }

    override fun isConfigurationFromContext(configuration: T, context: ConfigurationContext): Boolean {
        val virtualFile = context.location?.virtualFile ?: return false

        val moduleName = moduleNameAt(context)
        if (moduleName != null && isRtlumeFile(virtualFile)) {
            if (configuration.topModule != moduleName) return false
            val filelist = containingBuildFilelist(context, virtualFile)
            return if (filelist != null) {
                configuration.filelistPath == filelist.toString()
            } else {
                configuration.filelistPath.isBlank() && configuration.sourceFiles == mutableListOf(virtualFile.path)
            }
        }

        // File-level context: must not claim a configuration pinned to a module.
        if (configuration.topModule.isNotEmpty()) return false
        if (virtualFile.extension == "f") {
            return configuration.filelistPath == virtualFile.path
        }
        if (isRtlumeFile(virtualFile)) {
            return configuration.sourceFiles == mutableListOf(virtualFile.path)
        }
        return false
    }

    /** Display name for a generated configuration; open so each tool can tell itself apart from its siblings. */
    protected open fun configurationName(base: String): String = base

    private fun moduleNameAt(context: ConfigurationContext): String? {
        val element = context.psiLocation ?: return null
        return RtlumePortlessModule.nameOf(element)
    }

    /** The project root on disk; open so tests can supply one (a light fixture's `temp:` root has no nio path). */
    internal open fun projectRootPath(project: Project): Path? = RtlumeProjectPaths.projectRoot(project)?.toNioPath()

    /**
     * The project's build `.f` (absolute) when [compilationSource] is
     * BUILD_FILE, the file exists, parses cleanly and lists [source]; null
     * otherwise (caller falls back to single-file mode).
     */
    private fun containingBuildFilelist(context: ConfigurationContext, source: VirtualFile): Path? {
        val project = context.project
        val settings = RtlumeProjectSettings.getInstance(project)
        if (settings.compilationSource != RtlumeCompilationSource.BUILD_FILE) return null
        if (settings.buildFile.isBlank()) return null
        return try {
            val root = if (Path.of(settings.buildFile).isAbsolute) null else projectRootPath(project)
            val filelist = resolveBuildFilelist(root, settings.buildFile)
            if (!java.nio.file.Files.isRegularFile(filelist)) return null
            val parsed = parseFilelistOrNull(filelist) ?: return null
            val target = Path.of(source.path).normalize().toString()
            filelist.takeIf { parsed.files.contains(target) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            null
        }
    }
}
