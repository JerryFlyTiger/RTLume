package dev.rtlume.lang

import com.intellij.ide.actions.CreateFileFromTemplateAction
import com.intellij.ide.actions.CreateFileFromTemplateDialog
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.InputValidatorEx
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiFile

/**
 * New > SystemVerilog/Verilog File (PLAN.md §4 M13-2). Platform API only, so it
 * also loads in the PyCharm-based standalone IDE.
 */
class RtlumeCreateHdlFileAction : CreateFileFromTemplateAction(
    "SystemVerilog/Verilog File",
    "Create a new SystemVerilog or Verilog file from a template",
    RtlumeIcons.FILE,
), DumbAware {

    public override fun buildDialog(project: Project, directory: PsiDirectory, builder: CreateFileFromTemplateDialog.Builder) {
        builder.setTitle("New SystemVerilog/Verilog File")
        builder.setValidator(NameValidator)
        for ((kind, template) in KINDS) builder.addKind(kind, RtlumeIcons.FILE, template)
    }

    /** The testbench gets a `tb_` prefix on the last path segment so it never collides with `<name>.sv`. */
    public override fun createFile(name: String, templateName: String, dir: PsiDirectory): PsiFile? {
        val finalName = if (templateName == TESTBENCH_TEMPLATE) withTbPrefix(name) else name
        return super.createFile(finalName, templateName, dir)
    }

    public override fun getActionName(directory: PsiDirectory?, newName: String, templateName: String?): String =
        "Creating $newName"

    /** Accepts `seg(/seg)*` where every segment is an HDL identifier (the platform splits on `/`). */
    internal object NameValidator : InputValidatorEx {
        private val IDENT = Regex("[A-Za-z_][A-Za-z0-9_$]*")
        private val HDL_EXT = Regex("\\.(sv|svh|v|vh)$", RegexOption.IGNORE_CASE)

        override fun getErrorText(inputString: String?): String? {
            val input = inputString?.trim().orEmpty()
            if (input.isEmpty()) return "Name must not be empty"
            if (HDL_EXT.containsMatchIn(input)) return "Do not add a file extension; it is added automatically"
            if (input.split('/').any { !IDENT.matches(it) }) {
                return "Use letters, digits, _ and $ only, not starting with a digit (use / for subdirectories)"
            }
            return null
        }

        override fun checkInput(inputString: String?): Boolean = getErrorText(inputString) == null

        override fun canClose(inputString: String?): Boolean = checkInput(inputString)
    }

    companion object {
        const val TESTBENCH_TEMPLATE = "SV Testbench"

        internal fun withTbPrefix(name: String): String {
            val trimmed = name.trim()
            val slash = trimmed.lastIndexOf('/')
            val last = trimmed.substring(slash + 1)
            return if (last.startsWith("tb_")) trimmed else trimmed.substring(0, slash + 1) + "tb_" + last
        }

        /** Dialog kind -> internal file template name (registered in plugin.xml). */
        val KINDS: List<Pair<String, String>> = listOf(
            "SV Module" to "SV Module",
            "SV Interface" to "SV Interface",
            "SV Package" to "SV Package",
            "SV Testbench" to TESTBENCH_TEMPLATE,
            "Verilog Module" to "Verilog Module",
        )
    }
}
