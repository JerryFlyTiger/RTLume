package dev.rtlume.lang

import com.intellij.lexer.Lexer
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.colors.TextAttributesKey.createTextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.tree.IElementType

object RtlumeHighlightingColors {
    @JvmField val KEYWORD = createTextAttributesKey("RTLUME_KEYWORD", DefaultLanguageHighlighterColors.KEYWORD)
    @JvmField val IDENTIFIER = createTextAttributesKey("RTLUME_IDENTIFIER", DefaultLanguageHighlighterColors.IDENTIFIER)
    @JvmField val ESCAPED_IDENTIFIER = createTextAttributesKey("RTLUME_ESCAPED_IDENTIFIER", DefaultLanguageHighlighterColors.IDENTIFIER)
    @JvmField val SYSTEM_IDENTIFIER = createTextAttributesKey("RTLUME_SYSTEM_IDENTIFIER", DefaultLanguageHighlighterColors.STATIC_METHOD)
    @JvmField val DIRECTIVE = createTextAttributesKey("RTLUME_DIRECTIVE", DefaultLanguageHighlighterColors.METADATA)
    @JvmField val MACRO_USAGE = createTextAttributesKey("RTLUME_MACRO_USAGE", DefaultLanguageHighlighterColors.MARKUP_ENTITY)
    @JvmField val NUMBER = createTextAttributesKey("RTLUME_NUMBER", DefaultLanguageHighlighterColors.NUMBER)
    @JvmField val STRING = createTextAttributesKey("RTLUME_STRING", DefaultLanguageHighlighterColors.STRING)
    @JvmField val LINE_COMMENT = createTextAttributesKey("RTLUME_LINE_COMMENT", DefaultLanguageHighlighterColors.LINE_COMMENT)
    @JvmField val BLOCK_COMMENT = createTextAttributesKey("RTLUME_BLOCK_COMMENT", DefaultLanguageHighlighterColors.BLOCK_COMMENT)
    @JvmField val OPERATOR = createTextAttributesKey("RTLUME_OPERATOR", DefaultLanguageHighlighterColors.OPERATION_SIGN)
    @JvmField val PARENTHESES = createTextAttributesKey("RTLUME_PARENTHESES", DefaultLanguageHighlighterColors.PARENTHESES)
    @JvmField val BRACKETS = createTextAttributesKey("RTLUME_BRACKETS", DefaultLanguageHighlighterColors.BRACKETS)
    @JvmField val BRACES = createTextAttributesKey("RTLUME_BRACES", DefaultLanguageHighlighterColors.BRACES)
    @JvmField val ATTRIBUTE = createTextAttributesKey("RTLUME_ATTRIBUTE", DefaultLanguageHighlighterColors.METADATA)
    @JvmField val BAD_CHARACTER = createTextAttributesKey("RTLUME_BAD_CHARACTER", com.intellij.openapi.editor.HighlighterColors.BAD_CHARACTER)
}

private val NO_HIGHLIGHTS = emptyArray<TextAttributesKey>()

/** Shared by both languages: same lexer, same token->color mapping. */
class RtlumeSyntaxHighlighter(private val languageDefaultVersion: Int) : SyntaxHighlighterBase() {
    override fun getHighlightingLexer(): Lexer = RtlumeLexer(languageDefaultVersion)

    override fun getTokenHighlights(tokenType: IElementType): Array<TextAttributesKey> {
        val key = when (tokenType) {
            RtlumeTokenTypes.IDENTIFIER -> RtlumeHighlightingColors.IDENTIFIER
            RtlumeTokenTypes.ESCAPED_IDENTIFIER -> RtlumeHighlightingColors.ESCAPED_IDENTIFIER
            RtlumeTokenTypes.SYSTEM_IDENTIFIER -> RtlumeHighlightingColors.SYSTEM_IDENTIFIER
            RtlumeTokenTypes.DIRECTIVE -> RtlumeHighlightingColors.DIRECTIVE
            RtlumeTokenTypes.MACRO_USAGE -> RtlumeHighlightingColors.MACRO_USAGE
            RtlumeTokenTypes.MACRO_LINE_CONTINUATION -> RtlumeHighlightingColors.DIRECTIVE
            RtlumeTokenTypes.NUMBER, RtlumeTokenTypes.UNBASED_UNSIZED_LITERAL, RtlumeTokenTypes.BASE_SPECIFIER ->
                RtlumeHighlightingColors.NUMBER
            RtlumeTokenTypes.STRING -> RtlumeHighlightingColors.STRING
            RtlumeTokenTypes.LINE_COMMENT -> RtlumeHighlightingColors.LINE_COMMENT
            RtlumeTokenTypes.BLOCK_COMMENT -> RtlumeHighlightingColors.BLOCK_COMMENT
            RtlumeTokenTypes.LPAREN, RtlumeTokenTypes.RPAREN, RtlumeTokenTypes.CAST_APOSTROPHE ->
                RtlumeHighlightingColors.PARENTHESES
            RtlumeTokenTypes.LBRACKET, RtlumeTokenTypes.RBRACKET -> RtlumeHighlightingColors.BRACKETS
            RtlumeTokenTypes.LBRACE, RtlumeTokenTypes.RBRACE, RtlumeTokenTypes.ASSIGNMENT_PATTERN_START ->
                RtlumeHighlightingColors.BRACES
            RtlumeTokenTypes.OPERATOR -> RtlumeHighlightingColors.OPERATOR
            RtlumeTokenTypes.ATTR_START, RtlumeTokenTypes.ATTR_END -> RtlumeHighlightingColors.ATTRIBUTE
            com.intellij.psi.TokenType.BAD_CHARACTER -> RtlumeHighlightingColors.BAD_CHARACTER
            else -> if (RtlumeTokenTypes.KEYWORDS.contains(tokenType)) RtlumeHighlightingColors.KEYWORD else null
        }
        return if (key == null) NO_HIGHLIGHTS else arrayOf(key)
    }
}

class SystemVerilogSyntaxHighlighterFactory : SyntaxHighlighterFactory() {
    override fun getSyntaxHighlighter(project: Project?, virtualFile: VirtualFile?): SyntaxHighlighter =
        RtlumeSyntaxHighlighter(RtlumeKeywords.SYSTEM_VERILOG_DEFAULT)
}

class VerilogSyntaxHighlighterFactory : SyntaxHighlighterFactory() {
    override fun getSyntaxHighlighter(project: Project?, virtualFile: VirtualFile?): SyntaxHighlighter =
        RtlumeSyntaxHighlighter(RtlumeKeywords.VERILOG_DEFAULT)
}
