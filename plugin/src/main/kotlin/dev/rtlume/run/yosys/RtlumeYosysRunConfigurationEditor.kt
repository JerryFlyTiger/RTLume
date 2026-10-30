package dev.rtlume.run.yosys

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import javax.swing.JComponent

/** Editor UI for [RtlumeYosysRunConfiguration]; same structure as the Verilator editor, minus its tool flags. */
class RtlumeYosysRunConfigurationEditor : SettingsEditor<RtlumeYosysRunConfiguration>() {

    private var filelistPath: String = ""
    private var sourceFilesText: String = ""
    private var topModule: String = ""
    private var workingDirectory: String = ""

    private var panel: DialogPanel? = null

    override fun resetEditorFrom(s: RtlumeYosysRunConfiguration) {
        filelistPath = s.filelistPath
        sourceFilesText = s.sourceFiles.joinToString("\n")
        topModule = s.topModule
        workingDirectory = s.workingDirectory
        panel?.reset()
    }

    override fun applyEditorTo(s: RtlumeYosysRunConfiguration) {
        panel?.apply()
        s.filelistPath = filelistPath.trim()
        s.sourceFiles = sourceFilesText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        s.topModule = topModule.trim()
        s.workingDirectory = workingDirectory.trim()
    }

    override fun createEditor(): JComponent {
        val newPanel = panel {
            row("Filelist (.f):") {
                textFieldWithBrowseButton(FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor().withTitle("Select Filelist"))
                    .bindText(::filelistPath)
                    .align(AlignX.FILL)
                    .resizableColumn()
            }.comment("Leave empty to use the source file(s) below instead.")
            row("Source file(s):") {
                cell(JBTextArea())
                    .bindText(::sourceFilesText)
                    .align(AlignX.FILL)
                    .resizableColumn()
                    .rows(4)
            }.comment("One path per line. Leave empty to use the filelist above instead.")
            row("Top module:") {
                textField().bindText(::topModule).align(AlignX.FILL).resizableColumn()
            }.comment("Leave empty to let Yosys pick the top module automatically.")
            row("Working directory:") {
                textFieldWithBrowseButton(FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Select Working Directory"))
                    .bindText(::workingDirectory).align(AlignX.FILL).resizableColumn()
            }.comment("Leave empty to use the project base directory.")
        }
        panel = newPanel
        return newPanel
    }
}
