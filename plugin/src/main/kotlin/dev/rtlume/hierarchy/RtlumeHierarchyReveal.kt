package dev.rtlume.hierarchy

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import dev.rtlume.lsp.RtlumeLspNotifications
import org.jetbrains.concurrency.Promise

/** PLAN.md M17 D1: opens the "RTLume Hierarchy" tool window and selects an instance in it. */
object RtlumeHierarchyReveal {

    /**
     * Shows the tool window and selects [hierPath] in its panel. Safe from any thread (hops to the EDT).
     * A "tree is built but has no such path" result raises a notification; a non-tree card
     * (no compilation source / no client) shows its own explanation and raises nothing.
     */
    fun reveal(project: Project, hierPath: String) {
        ApplicationManager.getApplication().invokeLater({
            val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(RtlumeHierarchyToolWindowFactory.TOOL_WINDOW_ID)
            if (toolWindow == null) {
                thisLogger().debug("reveal($hierPath): no ${RtlumeHierarchyToolWindowFactory.TOOL_WINDOW_ID} tool window")
                return@invokeLater
            }
            toolWindow.show {
                val panel = toolWindow.contentManager.contents.map { it.component }.filterIsInstance<RtlumeHierarchyPanel>().firstOrNull()
                if (panel == null) {
                    thisLogger().debug("reveal($hierPath): tool window has no hierarchy panel")
                } else {
                    selectAndReport(project, panel, hierPath)
                }
            }
        }, { project.isDisposed })
    }

    /** Split out of [reveal] so tests can drive it without a real tool window. */
    internal fun selectAndReport(project: Project, panel: RtlumeHierarchyPanel, hierPath: String): Promise<Boolean?> =
        panel.selectHierPath(hierPath).onSuccess { found ->
            if (found == false) RtlumeLspNotifications.notifyHierarchyInstanceNotFound(project, hierPath)
        }
}
