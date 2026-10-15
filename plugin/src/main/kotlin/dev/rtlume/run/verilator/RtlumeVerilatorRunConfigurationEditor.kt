package dev.rtlume.run.verilator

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

/** Editor UI for [RtlumeVerilatorRunConfiguration]; same structure as the iverilog editor. */
class RtlumeVerilatorRunConfigurationEditor : SettingsEditor<RtlumeVerilatorRunConfiguration>() {

    private var filelistPath: String = ""
    private var sourceFilesText: String = ""
    private var topModule: String = ""
    private var workingDirectory: String = ""
    private var warningsFatal: Boolean = false
    private var traceEnabled: Boolean = true
    private var extraVerilatorArgs: String = ""
    private var extraSimulationArgs: String = ""

    private var panel: DialogPanel? = null

    override fun resetEditorFrom(s: RtlumeVerilatorRunConfiguration) {
        filelistPath = s.filelistPath
        sourceFilesText = s.sourceFiles.joinToString("\n")
        topModule = s.topModule
        workingDirectory = s.workingDirectory
        warningsFatal = s.warningsFatal
        traceEnabled = s.traceEnabled
        extraVerilatorArgs = s.extraVerilatorArgs
        extraSimulationArgs = s.extraSimulationArgs
        panel?.reset()
    }

    override fun applyEditorTo(s: RtlumeVerilatorRunConfiguration) {
        panel?.apply()
        s.filelistPath = filelistPath.trim()
        s.sourceFiles = sourceFilesText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        s.topModule = topModule.trim()
        s.workingDirectory = workingDirectory.trim()
        s.warningsFatal = warningsFatal
        s.traceEnabled = traceEnabled
        s.extraVerilatorArgs = extraVerilatorArgs.trim()
        s.extraSimulationArgs = extraSimulationArgs.trim()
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
            row("Top module (--top-module):") {
                textField().bindText(::topModule).align(AlignX.FILL).resizableColumn()
            }
            row("Working directory:") {
                textFieldWithBrowseButton(FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Select Working Directory"))
                    .bindText(::workingDirectory).align(AlignX.FILL).resizableColumn()
            }.comment("Leave empty to use the project base directory.")
            row {
                checkBox("Warnings are fatal (omit -Wno-fatal)").bindSelected(::warningsFatal)
            }
            row {
                checkBox("Enable waveform tracing (--trace)").bindSelected(::traceEnabled)
            }
            row("Extra verilator args:") {
                textField().bindText(::extraVerilatorArgs).align(AlignX.FILL).resizableColumn()
            }
            row("Extra simulation args (plusargs):") {
                textField().bindText(::extraSimulationArgs).align(AlignX.FILL).resizableColumn()
            }
        }
        panel = newPanel
        return newPanel
    }
}
