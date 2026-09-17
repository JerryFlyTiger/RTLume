package dev.rtlume.lang

import com.intellij.lexer.Lexer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** The JFlex lexical-state part of a packed [Lexer.getState] value (PLAN.md §4 M1 bit layout). */
fun lexicalStateOf(state: Int): Int = _RtlumeFlexLexer.lexicalStateOf(state)

/** One line per token: `TYPE ('text')`. Newlines in text are escaped so the dump stays one-line-per-token. */
fun dumpTokens(lexer: Lexer, text: CharSequence): String {
    lexer.start(text, 0, text.length, 0)
    val sb = StringBuilder()
    while (true) {
        val type = lexer.tokenType ?: break
        val tokenText = text.subSequence(lexer.tokenStart, lexer.tokenEnd).toString()
            .replace("\\", "\\\\")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
        sb.append(type).append(" ('").append(tokenText).append("')\n")
        lexer.advance()
    }
    return sb.toString()
}

/** Requirement #12: tokens must be contiguous, non-empty, and cover the whole input; lexing must terminate. */
fun assertContiguousNonEmptyTokens(lexer: Lexer, text: CharSequence) {
    lexer.start(text, 0, text.length, 0)
    var expectedStart = 0
    var tokenCount = 0
    while (true) {
        val type = lexer.tokenType ?: break
        tokenCount++
        assertEquals("token #$tokenCount ($type) must start where the previous one ended", expectedStart, lexer.tokenStart)
        assertTrue("token #$tokenCount ($type) must not be empty", lexer.tokenEnd > lexer.tokenStart)
        expectedStart = lexer.tokenEnd
        lexer.advance()
        // Safety valve: fail fast instead of hanging the test runner if a bug makes this loop forever.
        assertTrue("lexer did not terminate after ${text.length * 2 + 100} tokens", tokenCount < text.length * 2 + 100)
    }
    assertEquals("tokens must cover the whole input", text.length, expectedStart)
}

/**
 * checkCorrectRestart-style test: restart the lexer at every token boundary
 * using the state recorded there, and verify the resulting token stream
 * (from that point on) matches what a full lex from the start produces.
 *
 * Lexer.getState() is queried *after* a token's action has already run
 * (e.g. any yybegin() inside it), so the state recorded "at" token i is the
 * state needed to resume lexing at token i's *end* (== token i+1's start),
 * not at token i's own start -- that's also how IntelliJ's real incremental
 * highlighter picks a resume point (state of the last unaffected token,
 * offset of the following one). Token 0's resume-at-its-own-start state is
 * always the fixed initial state (0).
 */
fun assertRestartConsistency(newLexer: () -> Lexer, text: CharSequence) {
    val full = newLexer()
    full.start(text, 0, text.length, 0)
    data class Tok(val start: Int, val end: Int, val type: Any?, val stateAfter: Int)

    val tokens = mutableListOf<Tok>()
    while (true) {
        val type = full.tokenType ?: break
        tokens += Tok(full.tokenStart, full.tokenEnd, type, full.state)
        full.advance()
    }

    for (boundary in tokens.indices) {
        val restartState = if (boundary == 0) 0 else tokens[boundary - 1].stateAfter
        val restartOffset = tokens[boundary].start
        val restarted = newLexer()
        restarted.start(text, restartOffset, text.length, restartState)
        var i = boundary
        while (true) {
            val type = restarted.tokenType
            if (i >= tokens.size) {
                assertEquals("restarted lexer produced an extra token at boundary $boundary", null, type)
                break
            }
            assertEquals("token type mismatch restarting at boundary $boundary", tokens[i].type, type)
            assertEquals("token start mismatch restarting at boundary $boundary", tokens[i].start, restarted.tokenStart)
            assertEquals("token end mismatch restarting at boundary $boundary", tokens[i].end, restarted.tokenEnd)
            restarted.advance()
            i++
        }
    }
}

/**
 * Defense against the "a lexical state never exits" class of bug (PLAN.md
 * §4 M1 review item 1: `DEFINE_LINE_STATE` never exited, so every later
 * token in the file was silently lexed under the wrong state). For input
 * whose text ends in a plain newline, every one of this grammar's xstates
 * (`DEFINE_LINE_STATE`, `ATTR_STATE`, `ATTR_STATE_IN_DEFINE`,
 * `BASED_VALUE_STATE`, `BEGIN_KEYWORDS_ARG_STATE`) must have unwound back
 * to YYINITIAL by the time lexing reaches that final newline.
 *
 * Skipped (not asserted) when the text ends inside a still-open, EOF-
 * terminated block comment or string -- that's the one legitimate way for a
 * file to end in a non-YYINITIAL-adjacent state, since those tokens are
 * matched as a single whole-token regex with no intervening `yybegin()`
 * (see BLOCK_COMMENT_UNTERMINATED / STRING_UNTERMINATED in Rtlume.flex), so
 * whatever ordinary state was active when the comment/string opened is
 * still the state in force at EOF. Detected via "the last non-whitespace
 * token is a BLOCK_COMMENT/STRING that runs all the way to the end of the
 * input": that's what an EOF-terminated (i.e. genuinely unterminated)
 * comment/string looks like. A *terminated* comment/string -- including one
 * immediately followed only by trailing whitespace/newline -- ends before
 * the input's end and is not skipped.
 */
fun assertFinalLexicalStateIsZeroForPlainNewlineEnding(newLexer: () -> Lexer, text: CharSequence) {
    if (text.isEmpty() || text.last() != '\n') return
    val lexer = newLexer()
    lexer.start(text, 0, text.length, 0)
    var lastNonWhitespaceType: Any? = null
    var lastNonWhitespaceEnd = 0
    var finalState = 0
    while (true) {
        val type = lexer.tokenType ?: break
        if (type != RtlumeTokenTypes.WHITE_SPACE) {
            lastNonWhitespaceType = type
            lastNonWhitespaceEnd = lexer.tokenEnd
        }
        finalState = lexer.state
        lexer.advance()
    }
    val lastNonWhitespaceRunsToEof = lastNonWhitespaceEnd == text.length
    if (lastNonWhitespaceRunsToEof &&
        (lastNonWhitespaceType == RtlumeTokenTypes.BLOCK_COMMENT || lastNonWhitespaceType == RtlumeTokenTypes.STRING)
    ) {
        return
    }
    assertEquals(
        "expected lexical state 0 (YYINITIAL) after the file's final newline, " +
            "got ${lexicalStateOf(finalState)} -- some xstate never exited",
        0,
        lexicalStateOf(finalState),
    )
}
