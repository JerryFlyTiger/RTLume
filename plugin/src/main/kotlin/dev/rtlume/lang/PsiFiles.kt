package dev.rtlume.lang

import com.intellij.extapi.psi.PsiFileBase
import com.intellij.psi.FileViewProvider
import javax.swing.Icon

/**
 * M1: flat PSI file -- children are the real JFlex token stream (keywords,
 * identifiers, literals, ...), but still one flat list with no tree
 * structure (PLAN.md §2: no grammar). Deliberately does NOT implement
 * PsiNamedElement / PsiNameIdentifierOwner
 * (see PLAN.md §2): all navigation/refactoring features are owned by the
 * LSP client (slang-server), not by PSI.
 */
class SystemVerilogFile(viewProvider: FileViewProvider) : PsiFileBase(viewProvider, SystemVerilogLanguage) {
    override fun getFileType() = SystemVerilogFileType
    override fun getIcon(flags: Int): Icon = RtlumeIcons.FILE
    override fun toString(): String = "SystemVerilog File"
}

class VerilogFile(viewProvider: FileViewProvider) : PsiFileBase(viewProvider, VerilogLanguage) {
    override fun getFileType() = VerilogFileType
    override fun getIcon(flags: Int): Icon = RtlumeIcons.FILE
    override fun toString(): String = "Verilog File"
}
