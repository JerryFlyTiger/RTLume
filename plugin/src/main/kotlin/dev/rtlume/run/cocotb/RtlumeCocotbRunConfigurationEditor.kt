package dev.rtlume.run.cocotb

import com.intellij.execution.configuration.EnvironmentVariablesComponent
import com.intellij.execution.configuration.EnvironmentVariablesData
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import javax.swing.JComponent

/** Editor UI for [RtlumeCocotbRunConfiguration]; same structure as the Yosys editor. */
class RtlumeCocotbRunConfigurationEditor(project: Project) : SettingsEditor<RtlumeCocotbRunConfiguration>() {

    private var workingDirectory: String = ""
    private var makeTarget: String = ""
    private var makeArgs: String = ""
    private var testFilter: String = ""

    private val envField = EnvironmentVariablesComponent(project)

    private var panel: DialogPanel? = null

    override fun resetEditorFrom(s: RtlumeCocotbRunConfiguration) {
        workingDirectory = s.workingDirectory
        makeTarget = s.makeTarget
        makeArgs = s.makeArgs
        testFilter = s.testFilter
        envField.envData = EnvironmentVariablesData.create(s.envs, s.passParentEnvs)
        panel?.reset()
    }

    override fun applyEditorTo(s: RtlumeCocotbRunConfiguration) {
        panel?.apply()
        s.workingDirectory = workingDirectory.trim()
        s.makeTarget = makeTarget.trim()
        s.makeArgs = makeArgs.trim()
        s.testFilter = testFilter.trim()
        s.envs = LinkedHashMap(envField.envData.envs)
        s.passParentEnvs = envField.envData.isPassParentEnvs
    }

    override fun createEditor(): JComponent {
        val newPanel = panel {
            row("Working directory:") {
                textFieldWithBrowseButton(FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Select Working Directory"))
                    .bindText(::workingDirectory).align(AlignX.FILL).resizableColumn()
            }.comment("The directory with the Makefile.")
            row("Make target:") {
                textField().bindText(::makeTarget).align(AlignX.FILL).resizableColumn()
            }.comment("Leave empty to use make's default target.")
            row("Make arguments:") {
                textField().bindText(::makeArgs).align(AlignX.FILL).resizableColumn()
            }.comment("For example <code>SIM=icarus WAVES=1</code>.")
            row("Test filter:") {
                textField().bindText(::testFilter).align(AlignX.FILL).resizableColumn()
            }.comment(
                "Sets <code>COCOTB_TEST_FILTER</code>. Leave empty to run all tests. " +
                    "Only letters, digits and <code>_ . ^ * + ? [ ] { } , -</code> are allowed, " +
                    "and <code>$</code> only as the last character.",
                MAX_LINE_LENGTH_WORD_WRAP,
            )
            // EnvironmentVariablesComponent is a LabeledComponent and brings its own label.
            row {
                cell(envField).align(AlignX.FILL).resizableColumn()
            }
        }
        panel = newPanel
        return newPanel
    }
}
