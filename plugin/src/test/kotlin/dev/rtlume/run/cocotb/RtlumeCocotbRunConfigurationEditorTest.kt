package dev.rtlume.run.cocotb

import com.intellij.execution.configuration.EnvironmentVariablesComponent
import com.intellij.execution.configuration.EnvironmentVariablesData
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.components.JBTextField
import dev.rtlume.RtlumePlatformTestCase

/** PLAN.md M22-B1b: the editor's reset/apply wiring, touching the UI components themselves. */
class RtlumeCocotbRunConfigurationEditorTest : RtlumePlatformTestCase() {

    private fun newConfiguration(): RtlumeCocotbRunConfiguration =
        RtlumeCocotbRunConfiguration(project, RtlumeCocotbConfigurationType.getInstance(), "test")

    @Suppress("UNCHECKED_CAST")
    private fun editorOf(c: RtlumeCocotbRunConfiguration): SettingsEditor<RunConfiguration> {
        val e = c.configurationEditor
        assertTrue("expected the cocotb editor, got $e", e is RtlumeCocotbRunConfigurationEditor)
        return e as SettingsEditor<RunConfiguration>
    }

    /** Input components in DSL row order: working dir, target, make args, test filter, env. */
    private fun inputsOf(root: java.awt.Component): List<java.awt.Component> {
        val inputs = ArrayList<java.awt.Component>()
        fun walk(c: java.awt.Component) {
            if (c is EnvironmentVariablesComponent) { // its inner text field is not a separate input
                inputs.add(c)
                return
            }
            if (c is TextFieldWithBrowseButton) {
                inputs.add(c)
                return
            }
            if (c is JBTextField) { // not the comment labels, which are JTextComponents too
                inputs.add(c)
                return
            }
            if (c is java.awt.Container) c.components.forEach(::walk)
        }
        walk(root)
        assertEquals("expected 5 input components, got $inputs", 5, inputs.size)
        assertTrue(inputs[4] is EnvironmentVariablesComponent)
        return inputs
    }

    private fun textOf(c: java.awt.Component): String =
        when (c) {
            is TextFieldWithBrowseButton -> c.text
            is javax.swing.text.JTextComponent -> c.text
            else -> fail("unexpected component $c").let { "" }
        }

    private fun setText(c: java.awt.Component, text: String) {
        when (c) {
            is TextFieldWithBrowseButton -> c.text = text
            is javax.swing.text.JTextComponent -> c.text = text
            else -> fail("unexpected component $c")
        }
    }

    /** Reset must put each value into its own component. */
    fun testResetFillsTheUiComponents() {
        val source = newConfiguration()
        source.workingDirectory = "/p/wd"
        source.makeTarget = "sim"
        source.makeArgs = "SIM=icarus"
        source.testFilter = "^m.t$"
        source.envs = mutableMapOf("A" to "1")
        source.passParentEnvs = false

        val editor = editorOf(source)
        try {
            val root = editor.component
            editor.resetFrom(source)
            val inputs = inputsOf(root)
            assertEquals("/p/wd", textOf(inputs[0]))
            assertEquals("sim", textOf(inputs[1]))
            assertEquals("SIM=icarus", textOf(inputs[2]))
            assertEquals("^m.t$", textOf(inputs[3]))
            val env = (inputs[4] as EnvironmentVariablesComponent).envData
            assertEquals(mapOf("A" to "1"), env.envs)
            assertFalse(env.isPassParentEnvs)
        } finally {
            editor.dispose()
        }
    }

    fun testResetThenApplyRoundTripsAllFields() {
        val source = newConfiguration()
        source.workingDirectory = "/p/wd"
        source.makeTarget = "sim"
        source.makeArgs = "SIM=icarus WAVES=1"
        source.testFilter = "^m.t$"
        source.envs = mutableMapOf("A" to "1", "B" to "2")
        source.passParentEnvs = false

        val editor = editorOf(source)
        try {
            editor.component
            editor.resetFrom(source)
            val target = newConfiguration()
            editor.applyTo(target)
            assertEquals("/p/wd", target.workingDirectory)
            assertEquals("sim", target.makeTarget)
            assertEquals("SIM=icarus WAVES=1", target.makeArgs)
            assertEquals("^m.t$", target.testFilter)
            assertEquals(mapOf("A" to "1", "B" to "2"), target.envs)
            assertFalse(target.passParentEnvs)
        } finally {
            editor.dispose()
        }
    }

    /** Edits the UI components directly, then applies: guards `panel?.apply()` and every binding's target field. */
    fun testApplyReadsValuesTypedIntoTheUi() {
        val editor = editorOf(newConfiguration())
        try {
            val root = editor.component
            editor.resetFrom(newConfiguration())
            val inputs = inputsOf(root)
            setText(inputs[0], "  /ui/wd ")
            setText(inputs[1], " ui_target ")
            setText(inputs[2], "\tX=1 Y=2 ")
            setText(inputs[3], " ^ui.t$ ")
            (inputs[4] as EnvironmentVariablesComponent).envData =
                EnvironmentVariablesData.create(mapOf("K" to "V"), false)

            val target = newConfiguration()
            editor.applyTo(target)
            assertEquals("/ui/wd", target.workingDirectory)
            assertEquals("ui_target", target.makeTarget)
            assertEquals("X=1 Y=2", target.makeArgs)
            assertEquals("^ui.t$", target.testFilter)
            assertEquals(mapOf("K" to "V"), target.envs)
            assertFalse(target.passParentEnvs)
        } finally {
            editor.dispose()
        }
    }

    /** The env component brings its own label; a second "Environment variables:" row label would duplicate it. */
    fun testEnvironmentVariablesLabelAppearsExactlyOnce() {
        val editor = editorOf(newConfiguration())
        try {
            val root = editor.component
            editor.resetFrom(newConfiguration())
            val env = inputsOf(root)[4] as EnvironmentVariablesComponent
            val text = env.label.text
            assertFalse("env label text is empty", text.isNullOrEmpty())
            val labels = ArrayList<javax.swing.JLabel>()
            fun walk(c: java.awt.Component) {
                if (c is javax.swing.JLabel && c.text == text) labels.add(c)
                if (c is java.awt.Container) c.components.forEach(::walk)
            }
            walk(root)
            assertEquals("labels with text \"$text\": $labels", 1, labels.size)
        } finally {
            editor.dispose()
        }
    }
}
