package dev.rtlume.run.waveform.embedded.jcef

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.jcef.JBCefApp
import dev.rtlume.run.waveform.embedded.EmbeddedWaveformHost

/** The JCEF side of [EmbeddedWaveformHost] (PLAN.md §4 M32 D2). Registered in `rtlume-jcef.xml` only. */
class RtlumeJcefWaveformHost : EmbeddedWaveformHost {

    override fun isSupported(): Boolean = JBCefApp.isSupported()

    /** Shows (does not activate, so focus stays in the editor) the waveform tool window. Hops to the EDT itself. */
    override fun show(project: Project) {
        ApplicationManager.getApplication().invokeLater({
            ToolWindowManager.getInstance(project).getToolWindow(RtlumeWaveformToolWindowFactory.TOOL_WINDOW_ID)?.show()
        }, project.disposed)
    }
}
