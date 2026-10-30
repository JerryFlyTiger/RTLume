package dev.rtlume.run.yosys

import com.intellij.execution.configurations.RunConfiguration
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import dev.rtlume.RtlumePlatformTestCase
import javax.swing.text.JTextComponent

/** PLAN.md M20-B1: the editor's reset/apply wiring for all four fields (review finding 2). */
class RtlumeYosysRunConfigurationEditorTest : RtlumePlatformTestCase() {

    private fun newConfiguration(): RtlumeYosysRunConfiguration =
        RtlumeYosysRunConfiguration(project, RtlumeYosysConfigurationType.getInstance(), "test")

    @Suppress("UNCHECKED_CAST")
    private fun editorOf(c: RtlumeYosysRunConfiguration): SettingsEditor<RunConfiguration> {
        val e = c.configurationEditor
        assertTrue("expected the Yosys editor, got $e", e is RtlumeYosysRunConfigurationEditor)
        return e as SettingsEditor<RunConfiguration>
    }

    fun testResetThenApplyRoundTripsAllFourFieldsDistinctly() {
        val source = newConfiguration()
        source.filelistPath = "/p/list.f"
        source.sourceFiles = mutableListOf("/p/a.sv", "/p/b.sv")
        source.topModule = "top_mod"
        source.workingDirectory = "/p/wd"

        val editor = editorOf(source)
        try {
            editor.component // builds the panel; throws if the DSL is broken
            editor.resetFrom(source)
            val target = newConfiguration()
            editor.applyTo(target)
            assertEquals("/p/list.f", target.filelistPath)
            assertEquals(listOf("/p/a.sv", "/p/b.sv"), target.sourceFiles)
            assertEquals("top_mod", target.topModule)
            assertEquals("/p/wd", target.workingDirectory)
        } finally {
            editor.dispose()
        }
    }

    fun testApplyTrimsWhitespaceOnEveryField() {
        val source = newConfiguration()
        source.filelistPath = "  /p/list.f \t"
        source.sourceFiles = mutableListOf("  /p/a.sv  ", "", "   ", "\t/p/b.sv", "  /p/my dir/c.sv ")
        source.topModule = "  top_mod  "
        source.workingDirectory = "\t/p/wd  "

        val editor = editorOf(source)
        try {
            editor.component
            editor.resetFrom(source)
            val target = newConfiguration()
            editor.applyTo(target)
            assertEquals("/p/list.f", target.filelistPath)
            assertEquals(listOf("/p/a.sv", "/p/b.sv", "/p/my dir/c.sv"), target.sourceFiles)
            assertEquals("top_mod", target.topModule)
            assertEquals("/p/wd", target.workingDirectory)
        } finally {
            editor.dispose()
        }
    }

    /**
     * Edits the UI components directly (not the editor's fields), then applies. Guards `panel?.apply()` and
     * the four `bindText` bindings, including which component feeds which field.
     * Components are collected in DSL row order: filelist, source files, top module, working directory.
     */
    fun testApplyReadsValuesTypedIntoTheUi() {
        val editor = editorOf(newConfiguration())
        try {
            val root = editor.component
            editor.resetFrom(newConfiguration())
            val inputs = ArrayList<java.awt.Component>()
            fun walk(c: java.awt.Component) {
                if (c is TextFieldWithBrowseButton) {
                    inputs.add(c) // its inner text field is not a separate input
                    return
                }
                if (c is JBTextArea || c is JBTextField) { // not the comment labels, which are JTextComponents too
                    inputs.add(c)
                    return
                }
                if (c is java.awt.Container) c.components.forEach(::walk)
            }
            walk(root)
            assertEquals("expected 4 input components (filelist, source files, top, working dir), got $inputs", 4, inputs.size)
            fun setText(c: java.awt.Component, text: String) {
                when (c) {
                    is TextFieldWithBrowseButton -> c.text = text
                    is JTextComponent -> c.text = text
                    else -> fail("unexpected component $c")
                }
            }
            setText(inputs[0], "  /ui/list.f ")
            setText(inputs[1], "  /ui/a.sv \n\n /ui/my dir/b.sv ")
            setText(inputs[2], " ui_top ")
            setText(inputs[3], "\t/ui/wd ")

            val target = newConfiguration()
            editor.applyTo(target)
            assertEquals("/ui/list.f", target.filelistPath)
            assertEquals(listOf("/ui/a.sv", "/ui/my dir/b.sv"), target.sourceFiles)
            assertEquals("ui_top", target.topModule)
            assertEquals("/ui/wd", target.workingDirectory)
        } finally {
            editor.dispose()
        }
    }
}
