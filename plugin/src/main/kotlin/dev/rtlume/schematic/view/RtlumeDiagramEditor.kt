package dev.rtlume.schematic.view

import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorLocation
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import dev.rtlume.schematic.DotNodeInfo
import dev.rtlume.schematic.DotPalette
import java.beans.PropertyChangeListener
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel

/** Everything one diagram tab shows (PLAN.md M23 D2). */
data class RtlumeDiagram(
    val title: String,
    val svg: String,
    val layout: DotLayout,
    val nodes: Map<String, DotNodeInfo>,
    val notes: List<String>,
    val workDirectory: Path,
    /** Palette this svg was generated with. */
    val palette: DotPalette,
)

/** In-memory file backing a diagram tab; never written to disk. */
class RtlumeDiagramFile(diagram: RtlumeDiagram) : LightVirtualFile(diagram.title) {
    var diagram: RtlumeDiagram = diagram
        private set

    private val listeners = CopyOnWriteArrayList<(RtlumeDiagram) -> Unit>()
    private var notifiedPalette: DotPalette = diagram.palette

    /**
     * Set by whoever opens the tab (M23 E); called on the EDT only when the IDE theme change
     * really switches the dot palette (see [paletteChanged]).
     */
    var onThemeChanged: ((RtlumeDiagramFile) -> Unit)? = null

    /** Replaces the diagram and tells every editor showing this file; call on the EDT. */
    fun update(d: RtlumeDiagram) {
        ApplicationManager.getApplication().assertIsDispatchThread()
        diagram = d
        notifiedPalette = d.palette
        for (l in listeners) l(d)
    }

    /** Calls [listener] after every [update] until [parent] is disposed. */
    fun addDiagramListener(parent: Disposable, listener: (RtlumeDiagram) -> Unit) {
        Disposer.register(parent) { listeners.remove(listener) }
        listeners.add(listener)
    }

    /**
     * Called by each editor on `lookAndFeelChanged`, on the EDT. That event also fires for font and scale
     * changes, and with a Split every editor of this file receives it, so only a real palette
     * change regenerates the diagram.
     */
    fun paletteChanged(current: DotPalette) {
        if (current == notifiedPalette) return
        notifiedPalette = current
        onThemeChanged?.invoke(this)
    }

    override fun isWritable(): Boolean = false
}

/** Dot palette for a bright or dark IDE theme. */
fun dotPaletteFor(bright: Boolean): DotPalette = if (bright) DotPalette.LIGHT else DotPalette.DARK

/** Dot palette matching the current IDE theme. */
fun currentDotPalette(): DotPalette = dotPaletteFor(JBColor.isBright())

const val DIAGRAM_EDITOR_TYPE_ID = "rtlume-diagram"

internal const val DIAGRAM_SCOPE_NOTE =
    "Note: module default parameters are shown, not instance parameters; " +
        "interface ports and other SystemVerilog subset constructs may be drawn wrongly."

class RtlumeDiagramEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile): Boolean = file is RtlumeDiagramFile

    override fun acceptRequiresReadAction(): Boolean = false

    override fun createEditor(project: Project, file: VirtualFile): FileEditor =
        RtlumeDiagramEditor(file as RtlumeDiagramFile)

    override fun getEditorTypeId(): String = DIAGRAM_EDITOR_TYPE_ID

    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

class RtlumeDiagramEditor(private val diagramFile: RtlumeDiagramFile) : UserDataHolderBase(), FileEditor {
    private val panel = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }

    init {
        rebuild()
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(
                LafManagerListener.TOPIC,
                LafManagerListener { diagramFile.paletteChanged(currentDotPalette()) },
            )
        diagramFile.addDiagramListener(this) { rebuild() }
    }

    /** Replaces the diagram shown, here and in every other editor of the file; call on the EDT. */
    fun setDiagram(d: RtlumeDiagram) {
        diagramFile.update(d)
    }

    private fun rebuild() {
        val d = diagramFile.diagram
        panel.removeAll()
        panel.border = JBUI.Borders.empty(8)
        panel.add(JBLabel(DIAGRAM_SCOPE_NOTE))
        panel.add(JBLabel(d.title))
        for (n in d.notes) panel.add(JBLabel(n))
        panel.revalidate()
        panel.repaint()
    }

    override fun getFile(): VirtualFile = diagramFile

    override fun getComponent(): JComponent = panel

    override fun getPreferredFocusedComponent(): JComponent? = null

    override fun getName(): String = "Diagram"

    override fun setState(state: FileEditorState) {}

    override fun isModified(): Boolean = false

    override fun isValid(): Boolean = true

    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}

    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}

    override fun getCurrentLocation(): FileEditorLocation? = null

    override fun dispose() {}
}
