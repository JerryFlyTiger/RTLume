package dev.rtlume.lang

import com.intellij.codeInsight.template.TemplateActionContext
import com.intellij.codeInsight.template.TemplateContextType
import com.intellij.psi.PsiFile

/**
 * Live template contexts (PLAN.md §4 M13-1). Decided from the file's language
 * and the lexer token at the template key, never from PSI structure: the PSI
 * is flat by design (PLAN.md §2), and a template must not fire inside a
 * comment or string where the user is typing prose.
 */
private fun inCode(context: TemplateActionContext, accepts: (PsiFile) -> Boolean): Boolean {
    val file = context.file
    if (!accepts(file)) return false
    // At end of file there is no token at the offset; the one before it
    // (e.g. an unterminated line comment) is the one the caret sits in.
    val offset = context.startOffset
    val leaf = file.findElementAt(offset) ?: file.findElementAt(offset - 1) ?: return true
    val type = leaf.node.elementType
    return type !in RtlumeTokenTypes.COMMENTS && type !in RtlumeTokenTypes.STRINGS
}

/** Both SystemVerilog and Verilog; parent of the two language-specific contexts. */
class RtlumeHdlContextType : TemplateContextType("RTLume HDL") {
    override fun isInContext(context: TemplateActionContext): Boolean =
        inCode(context) { it.language == SystemVerilogLanguage || it.language == VerilogLanguage }
}

class RtlumeSvContextType : TemplateContextType("SystemVerilog") {
    override fun isInContext(context: TemplateActionContext): Boolean =
        inCode(context) { it.language == SystemVerilogLanguage }
}

class RtlumeVerilogContextType : TemplateContextType("Verilog") {
    override fun isInContext(context: TemplateActionContext): Boolean =
        inCode(context) { it.language == VerilogLanguage }
}
