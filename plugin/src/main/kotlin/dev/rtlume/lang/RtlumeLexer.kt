package dev.rtlume.lang

import com.intellij.lexer.LexerBase
import com.intellij.psi.tree.IElementType
import java.io.StringReader

/**
 * Wraps the JFlex-generated [_RtlumeFlexLexer] and packs/unpacks the
 * combined state (JFlex lexical state + `` `begin_keywords `` stack) into
 * the single int IntelliJ's [com.intellij.lexer.Lexer.getState] exposes.
 *
 * See PLAN.md §4 M1 for the bit layout (delegated to `_RtlumeFlexLexer`,
 * which owns `packState()`/`restoreKeywordState()`/`lexicalStateOf()`).
 *
 * State 0 means "language default keyword set, top-level (YYINITIAL)
 * lexical state" -- true by construction since an empty keyword stack
 * (depth 0) and YYINITIAL (JFlex state 0) both pack to zero bits.
 */
class RtlumeLexer(private val languageDefaultVersion: Int) : LexerBase() {
    private val flex = _RtlumeFlexLexer(StringReader(""))

    private var buffer: CharSequence = ""
    private var endOffset = 0
    private var tokenType: IElementType? = null

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        this.endOffset = endOffset
        flex.setLanguageDefault(languageDefaultVersion)
        flex.reset(buffer, startOffset, endOffset, _RtlumeFlexLexer.lexicalStateOf(initialState))
        flex.restoreKeywordState(initialState)
        advance()
    }

    override fun getState(): Int = flex.packState()

    override fun getTokenType(): IElementType? = tokenType

    override fun getTokenStart(): Int = flex.tokenStart

    override fun getTokenEnd(): Int = flex.tokenEnd

    override fun advance() {
        tokenType = flex.advance()
    }

    override fun getBufferSequence(): CharSequence = buffer

    override fun getBufferEnd(): Int = endOffset
}

private val _RtlumeFlexLexer.tokenStart: Int
    get() = getTokenStart()

private val _RtlumeFlexLexer.tokenEnd: Int
    get() = getTokenEnd()
