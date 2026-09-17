package dev.rtlume.lang

import com.intellij.lexer.Lexer
import com.intellij.psi.PsiFile
import com.intellij.psi.impl.search.IndexPatternBuilder
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet

/**
 * M1 flat PSI has no `PsiComment` (PLAN.md §2), so TODO search needs the
 * generic index-time path: hand the platform our lexer plus the comment
 * token set and it scans comment text for TODO/FIXME-style patterns itself
 * (`PsiTodoSearchHelper` / `IndexPatternSearch` read this, no PSI tree walk
 * needed).
 */
class RtlumeIndexPatternBuilder : IndexPatternBuilder {
    override fun getIndexingLexer(file: PsiFile): Lexer? =
        when (file.fileType) {
            SystemVerilogFileType -> RtlumeLexer(RtlumeKeywords.SYSTEM_VERILOG_DEFAULT)
            VerilogFileType -> RtlumeLexer(RtlumeKeywords.VERILOG_DEFAULT)
            else -> null
        }

    override fun getCommentTokenSet(file: PsiFile): TokenSet? =
        if (isRtlumeFileType(file.fileType)) RtlumeTokenTypes.COMMENTS else null

    override fun getCommentStartDelta(tokenType: IElementType?): Int = 0

    override fun getCommentEndDelta(tokenType: IElementType?): Int = 0
}
