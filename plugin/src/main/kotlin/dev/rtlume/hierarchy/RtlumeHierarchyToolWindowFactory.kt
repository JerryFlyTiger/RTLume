package dev.rtlume.hierarchy

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory

/**
 * PLAN.md §4 M6 spec 1: "RTLume Hierarchy" tool window, `isApplicableAsync`
 * (not the deprecated `isApplicable` - PLAN.md §4 M6 開工前偵察 /
 * `ToolWindowFactory.kt:23-30`), content created lazily in
 * [createToolWindowContent].
 */
class RtlumeHierarchyToolWindowFactory : ToolWindowFactory {

    override suspend fun isApplicableAsync(project: Project): Boolean = true

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = RtlumeHierarchyPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, null, false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
    }

    companion object {
        /** Must match `<toolWindow id=...>` in plugin.xml. */
        const val TOOL_WINDOW_ID = "RTLume Hierarchy"
    }
}
