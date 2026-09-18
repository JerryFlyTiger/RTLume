package dev.rtlume.run.iverilog

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import javax.swing.JComponent

/**
 * Editor UI for [RtlumeIverilogRunConfiguration] (PLAN.md §4 M5b spec 2).
 * Built once as a [DialogPanel] bound to this class's own `var` fields via
 * the Kotlin UI DSL's `bindText`/`bindSelected` (same style as
 * [dev.rtlume.settings.RtlumeSettingsConfigurable]); [resetEditorFrom]/
 * [applyEditorTo] copy those fields to/from the configuration and drive the
 * panel's own reset/apply so the widgets stay in sync.
 *
 * [sourceFilesText] holds one path per line - a plain multi-line text field
 * rather than a dedicated list-editing widget, since the field it mirrors
 * ([RtlumeIverilogRunOptions.sourceFiles]) is a flat list of absolute paths.
 */
class RtlumeIverilogRunConfigurationEditor : SettingsEditor<RtlumeIverilogRunConfiguration>() {

    private var filelistPath: String = ""
    private var sourceFilesText: String = ""
    private var topModule: String = ""
    private var workingDirectory: String = ""
    private var enableSv2012: Boolean = true
    private var extraIverilogArgs: String = ""
    private var extraVvpArgs: String = ""

    private var panel: DialogPanel? = null

    override fun resetEditorFrom(s: RtlumeIverilogRunConfiguration) {
        filelistPath = s.filelistPath
        sourceFilesText = s.sourceFiles.joinToString("\n")
        topModule = s.topModule
        workingDirectory = s.workingDirectory
        enableSv2012 = s.enableSv2012
        extraIverilogArgs = s.extraIverilogArgs
        extraVvpArgs = s.extraVvpArgs
        panel?.reset()
    }

    override fun applyEditorTo(s: RtlumeIverilogRunConfiguration) {
        panel?.apply()
        s.filelistPath = filelistPath.trim()
        s.sourceFiles = sourceFilesText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        s.topModule = topModule.trim()
        s.workingDirectory = workingDirectory.trim()
        s.enableSv2012 = enableSv2012
        s.extraIverilogArgs = extraIverilogArgs.trim()
        s.extraVvpArgs = extraVvpArgs.trim()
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
            row("Top module (-s):") {
                textField().bindText(::topModule).align(AlignX.FILL).resizableColumn()
            }
            row("Working directory:") {
                textFieldWithBrowseButton(FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Select Working Directory"))
                    .bindText(::workingDirectory).align(AlignX.FILL).resizableColumn()
            }.comment("Leave empty to use the project base directory.")
            row {
                checkBox("Enable SystemVerilog 2012 (-g2012)").bindSelected(::enableSv2012)
            }
            row("Extra iverilog args:") {
                textField().bindText(::extraIverilogArgs).align(AlignX.FILL).resizableColumn()
            }
            row("Extra vvp args (plusargs):") {
                textField().bindText(::extraVvpArgs).align(AlignX.FILL).resizableColumn()
            }
        }
        panel = newPanel
        return newPanel
    }
}
