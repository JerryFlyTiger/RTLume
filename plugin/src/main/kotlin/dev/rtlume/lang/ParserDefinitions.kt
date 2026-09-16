package dev.rtlume.lang

import com.intellij.lang.ASTNode
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiParser
import com.intellij.lexer.Lexer
import com.intellij.openapi.project.Project
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet

/**
 * M0/M1: trivial flat parser definition. One token, one leaf PSI element,
 * no grammar. Real grammar is M8 territory (only if a concrete gap is
 * found; see PLAN.md).
 */
class SystemVerilogParserDefinition : ParserDefinition {
    companion object {
        val FILE = IFileElementType(SystemVerilogLanguage)
    }

    override fun createLexer(project: Project): Lexer = RtlumeLexer()
    override fun createParser(project: Project): PsiParser = FlatPsiParser
    override fun getFileNodeType() = FILE
    override fun getCommentTokens(): TokenSet = TokenSet.EMPTY
    override fun getStringLiteralElements(): TokenSet = TokenSet.EMPTY
    override fun createElement(node: ASTNode): PsiElement = FlatPsiElement(node)
    override fun createFile(viewProvider: FileViewProvider): PsiFile = SystemVerilogFile(viewProvider)
}

class VerilogParserDefinition : ParserDefinition {
    companion object {
        val FILE = IFileElementType(VerilogLanguage)
    }

    override fun createLexer(project: Project): Lexer = RtlumeLexer()
    override fun createParser(project: Project): PsiParser = FlatPsiParser
    override fun getFileNodeType() = FILE
    override fun getCommentTokens(): TokenSet = TokenSet.EMPTY
    override fun getStringLiteralElements(): TokenSet = TokenSet.EMPTY
    override fun createElement(node: ASTNode): PsiElement = FlatPsiElement(node)
    override fun createFile(viewProvider: FileViewProvider): PsiFile = VerilogFile(viewProvider)
}
