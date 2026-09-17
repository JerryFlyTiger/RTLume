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
 * M1: still a trivial flat parser definition (PLAN.md §2: no grammar, one
 * leaf PSI element per token). The real content is the JFlex lexer, with
 * the default keyword version chosen per language.
 */
class SystemVerilogParserDefinition : ParserDefinition {
    companion object {
        val FILE = IFileElementType(SystemVerilogLanguage)
    }

    override fun createLexer(project: Project): Lexer = RtlumeLexer(RtlumeKeywords.SYSTEM_VERILOG_DEFAULT)
    override fun createParser(project: Project): PsiParser = FlatPsiParser
    override fun getFileNodeType() = FILE
    override fun getCommentTokens(): TokenSet = RtlumeTokenTypes.COMMENTS
    override fun getStringLiteralElements(): TokenSet = RtlumeTokenTypes.STRINGS
    override fun getWhitespaceTokens(): TokenSet = RtlumeTokenTypes.WHITESPACE
    override fun createElement(node: ASTNode): PsiElement = FlatPsiElement(node)
    override fun createFile(viewProvider: FileViewProvider): PsiFile = SystemVerilogFile(viewProvider)
}

class VerilogParserDefinition : ParserDefinition {
    companion object {
        val FILE = IFileElementType(VerilogLanguage)
    }

    override fun createLexer(project: Project): Lexer = RtlumeLexer(RtlumeKeywords.VERILOG_DEFAULT)
    override fun createParser(project: Project): PsiParser = FlatPsiParser
    override fun getFileNodeType() = FILE
    override fun getCommentTokens(): TokenSet = RtlumeTokenTypes.COMMENTS
    override fun getStringLiteralElements(): TokenSet = RtlumeTokenTypes.STRINGS
    override fun getWhitespaceTokens(): TokenSet = RtlumeTokenTypes.WHITESPACE
    override fun createElement(node: ASTNode): PsiElement = FlatPsiElement(node)
    override fun createFile(viewProvider: FileViewProvider): PsiFile = VerilogFile(viewProvider)
}
