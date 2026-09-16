package dev.rtlume.lang

import com.intellij.psi.tree.IElementType

/**
 * M0/M1 placeholder: the whole file is a single token. Real token types
 * (keywords, identifiers, literals, ...) land in M1 with the JFlex lexer.
 */
class RtlumeTokenType(debugName: String) : IElementType(debugName, null)

object RtlumeTokenTypes {
    @JvmField
    val WHOLE_FILE: IElementType = RtlumeTokenType("WHOLE_FILE")
}
