package dev.rtlume.lang

import com.intellij.lang.BracePair
import com.intellij.lang.PairedBraceMatcher
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType

/**
 * Structural braces: the usual `()[]{}`, the `(* *)` attribute delimiters,
 * and the paired keywords from PLAN.md §4 M1 (begin/end, module/endmodule, ...).
 */
class RtlumeBraceMatcher : PairedBraceMatcher {
    private val pairs: Array<BracePair> = buildList {
        add(BracePair(RtlumeTokenTypes.LPAREN, RtlumeTokenTypes.RPAREN, false))
        add(BracePair(RtlumeTokenTypes.LBRACKET, RtlumeTokenTypes.RBRACKET, false))
        add(BracePair(RtlumeTokenTypes.LBRACE, RtlumeTokenTypes.RBRACE, false))
        add(BracePair(RtlumeTokenTypes.ATTR_START, RtlumeTokenTypes.ATTR_END, false))
        RtlumeTokenTypes.PAIR_OPEN_TO_CLOSE.forEach { (open, close) ->
            add(BracePair(open, close, true))
        }
    }.toTypedArray()

    override fun getPairs(): Array<BracePair> = pairs

    override fun isPairedBracesAllowedBeforeType(lbraceType: IElementType, contextType: IElementType?): Boolean = true

    override fun getCodeConstructStart(file: PsiFile?, openingBraceOffset: Int): Int = openingBraceOffset
}
