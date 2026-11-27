package dev.rtlume.run.waveform.embedded.jcef

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.jcef.JBCefApp

/**
 * "RTLume Waveform" tool window hosting the embedded Surfer page. `isApplicableAsync` only
 * (not `isApplicable`/`shouldBeAvailable`: PLAN.md:1560, M6 verifyPlugin). Registered in `rtlume-jcef.xml`.
 */
class RtlumeWaveformToolWindowFactory : ToolWindowFactory {

    override suspend fun isApplicableAsync(project: Project): Boolean = JBCefApp.isSupported()

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val contentFactory = ContentFactory.getInstance()
        if (!JBCefApp.isSupported()) {
            val label = JBLabel("The embedded waveform viewer needs JCEF, which is not available in this IDE.")
            toolWindow.contentManager.addContent(contentFactory.createContent(label, null, false))
            return
        }
        val panel = RtlumeSurferPanel(project)
        val content = contentFactory.createContent(panel, null, false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
    }

    companion object {
        /** Must match `<toolWindow id=...>` in rtlume-jcef.xml. */
        const val TOOL_WINDOW_ID = "RTLume Waveform"
    }
}
