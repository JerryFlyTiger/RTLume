package dev.rtlume.run.waveform.embedded

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project

/**
 * Extension point implemented by the optional JCEF module (PLAN.md §4 M32). The core plugin only
 * asks it whether the embedded viewer can be used and to bring it to the front.
 */
interface EmbeddedWaveformHost {
    /** False when JCEF cannot be used in this IDE session. */
    fun isSupported(): Boolean

    /**
     * Brings the embedded viewer's tool window to the front. May be called from any thread; must not block
     * and must not wait for the EDT: implementations `invokeLater` themselves.
     */
    fun show(project: Project)

    companion object {
        val EP_NAME: ExtensionPointName<EmbeddedWaveformHost> = ExtensionPointName.create("dev.rtlume.embeddedWaveformHost")

        /** Not cached: the EP is dynamic. */
        fun current(): EmbeddedWaveformHost? = EP_NAME.extensionList.firstOrNull()
    }
}
