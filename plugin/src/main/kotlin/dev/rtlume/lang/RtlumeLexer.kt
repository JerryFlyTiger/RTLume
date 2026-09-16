package dev.rtlume.lang

import com.intellij.lexer.LexerBase
import com.intellij.psi.tree.IElementType

/**
 * M0 placeholder lexer: the entire buffer is a single WHOLE_FILE token.
 * Replaced by a real JFlex lexer in M1.
 */
class RtlumeLexer : LexerBase() {
    private var buffer: CharSequence = ""
    private var startOffset = 0
    private var endOffset = 0
    private var atStart = true

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        this.startOffset = startOffset
        this.endOffset = endOffset
        this.atStart = startOffset < endOffset
    }

    override fun getState(): Int = 0

    override fun getTokenType(): IElementType? = if (atStart) RtlumeTokenTypes.WHOLE_FILE else null

    override fun getTokenStart(): Int = startOffset

    override fun getTokenEnd(): Int = endOffset

    override fun advance() {
        atStart = false
    }

    override fun getBufferSequence(): CharSequence = buffer

    override fun getBufferEnd(): Int = endOffset
}
