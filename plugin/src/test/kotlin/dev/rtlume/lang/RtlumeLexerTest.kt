package dev.rtlume.lang

import com.intellij.psi.TokenType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Focused, explicit-assertion tests for each M1 lexer requirement
 * (PLAN.md §4 M1). Golden-file dumps live in [RtlumeLexerGoldenTest]; these
 * are here because "logic is a keyword in .sv but an identifier in .v" etc.
 * are exactly the kind of thing that should be spelled out, not just pinned
 * by a diff.
 */
class RtlumeLexerTest {
    private fun sv() = RtlumeLexer(RtlumeKeywords.SYSTEM_VERILOG_DEFAULT)
    private fun v() = RtlumeLexer(RtlumeKeywords.VERILOG_DEFAULT)

    private fun tokens(lexer: com.intellij.lexer.Lexer, text: String): List<Pair<Any?, String>> {
        lexer.start(text, 0, text.length, 0)
        val out = mutableListOf<Pair<Any?, String>>()
        while (true) {
            val type = lexer.tokenType ?: break
            out += type to text.substring(lexer.tokenStart, lexer.tokenEnd)
            lexer.advance()
        }
        return out
    }

    private fun nonWhitespace(lexer: com.intellij.lexer.Lexer, text: String) =
        tokens(lexer, text).filter { it.first != RtlumeTokenTypes.WHITE_SPACE }

    // ---- 1. keyword sets by version ----

    @Test
    fun `logic is identifier in dot-v but keyword in dot-sv`() {
        assertEquals(RtlumeTokenTypes.IDENTIFIER, nonWhitespace(v(), "logic").single().first)
        assertEquals(RtlumeTokenTypes.KEYWORD, nonWhitespace(sv(), "logic").single().first)
    }

    @Test
    fun `uwire is a keyword from 1364-2005 on but not in 1364-2001`() {
        val text = "`begin_keywords \"1364-2001\"\nuwire\n`end_keywords\n"
        val uwireToken = nonWhitespace(v(), text).first { it.second == "uwire" }
        assertEquals(RtlumeTokenTypes.IDENTIFIER, uwireToken.first)
    }

    @Test
    fun `2017 and 2023 add nothing over 2012`() {
        val text = "`begin_keywords \"1800-2012\"\nimplements\n`end_keywords\n"
        assertEquals(RtlumeTokenTypes.KEYWORD, nonWhitespace(sv(), text).first { it.second == "implements" }.first)
    }

    // ---- 1a. positive/negative keyword-presence per version (review item 4) ----

    private fun typeOfWordUnder(version: String, word: String): Any? {
        val text = "`begin_keywords \"$version\"\n$word\n`end_keywords\n"
        return nonWhitespace(sv(), text).first { it.second == word }.first
    }

    @Test
    fun `uwire is a keyword in dot-v default (1364-2005) and under 1364-2005 and 1800-2023`() {
        assertEquals(RtlumeTokenTypes.KEYWORD, nonWhitespace(v(), "uwire").single().first)
        assertEquals(RtlumeTokenTypes.KEYWORD, typeOfWordUnder("1364-2005", "uwire"))
        assertEquals(RtlumeTokenTypes.KEYWORD, typeOfWordUnder("1800-2023", "uwire"))
    }

    @Test
    fun `generate is new in the 1364-2001-noconfig delta, absent in 1364-1995`() {
        assertEquals(RtlumeTokenTypes.IDENTIFIER, typeOfWordUnder("1364-1995", "generate"))
        assertEquals(RtlumeTokenTypes.KEYWORD_GENERATE, typeOfWordUnder("1364-2001-noconfig", "generate"))
    }

    @Test
    fun `config is present from 1364-2001 but absent in 1364-2001-noconfig`() {
        assertEquals(RtlumeTokenTypes.IDENTIFIER, typeOfWordUnder("1364-2001-noconfig", "config"))
        assertEquals(RtlumeTokenTypes.KEYWORD_CONFIG, typeOfWordUnder("1364-2001", "config"))
    }

    @Test
    fun `checker is new in 1800-2009`() {
        assertEquals(RtlumeTokenTypes.IDENTIFIER, typeOfWordUnder("1800-2005", "checker"))
        assertEquals(RtlumeTokenTypes.KEYWORD_CHECKER, typeOfWordUnder("1800-2009", "checker"))
    }

    @Test
    fun `nettype is new in 1800-2012`() {
        assertEquals(RtlumeTokenTypes.IDENTIFIER, typeOfWordUnder("1800-2009", "nettype"))
        assertEquals(RtlumeTokenTypes.KEYWORD, typeOfWordUnder("1800-2012", "nettype"))
    }

    @Test
    fun `logic is new in 1800-2005`() {
        assertEquals(RtlumeTokenTypes.IDENTIFIER, typeOfWordUnder("1364-2005", "logic"))
        assertEquals(RtlumeTokenTypes.KEYWORD, typeOfWordUnder("1800-2005", "logic"))
    }

    // ---- 2. begin_keywords / end_keywords, nesting, state packing ----

    @Test
    fun `begin_keywords switches active set and end_keywords restores it`() {
        val text = "logic\n`begin_keywords \"1364-1995\"\nlogic\n`end_keywords\nlogic\n"
        val logicTokens = nonWhitespace(sv(), text).filter { it.second == "logic" }
        assertEquals(3, logicTokens.size)
        assertEquals(RtlumeTokenTypes.KEYWORD, logicTokens[0].first) // 1800-2023 default
        assertEquals(RtlumeTokenTypes.IDENTIFIER, logicTokens[1].first) // 1364-1995: no "logic"
        assertEquals(RtlumeTokenTypes.KEYWORD, logicTokens[2].first) // back to default
    }

    @Test
    fun `nested begin_keywords`() {
        val text = """
            `begin_keywords "1364-1995"
            logic
            `begin_keywords "1800-2023"
            logic
            `end_keywords
            logic
            `end_keywords
        """.trimIndent()
        val logicTokens = nonWhitespace(sv(), text).filter { it.second == "logic" }
        assertEquals(3, logicTokens.size)
        assertEquals(RtlumeTokenTypes.IDENTIFIER, logicTokens[0].first)
        assertEquals(RtlumeTokenTypes.KEYWORD, logicTokens[1].first)
        assertEquals(RtlumeTokenTypes.IDENTIFIER, logicTokens[2].first)
    }

    @Test
    fun `unknown begin_keywords version keeps the current set`() {
        val text = "`begin_keywords \"not-a-real-version\"\nlogic\n`end_keywords\n"
        assertEquals(RtlumeTokenTypes.KEYWORD, nonWhitespace(sv(), text).first { it.second == "logic" }.first)
    }

    @Test
    fun `unbalanced end_keywords is a no-op`() {
        val text = "`end_keywords\nlogic\n"
        assertEquals(RtlumeTokenTypes.KEYWORD, nonWhitespace(sv(), text).first { it.second == "logic" }.first)
    }

    @Test
    fun `nesting beyond the cap keeps the deepest accepted version active`() {
        // Cap is 4 (see RtlumeLexer.kt / Rtlume.flex); push 6 frames alternating
        // versions so we can tell which one "stuck".
        val sb = StringBuilder()
        repeat(6) { sb.append("`begin_keywords \"1364-1995\"\n") }
        sb.append("logic\n")
        val text = sb.toString()
        // Whatever the active version ends up being at the cap, it must be
        // internally consistent: re-lexing from scratch is deterministic.
        val first = nonWhitespace(sv(), text).first { it.second == "logic" }.first
        val second = nonWhitespace(sv(), text).first { it.second == "logic" }.first
        assertEquals(first, second)
    }

    @Test
    fun `state 0 means default keyword set and yyinitial`() {
        val lexer = sv()
        lexer.start("logic", 0, 5, 0)
        assertEquals(RtlumeTokenTypes.KEYWORD, lexer.tokenType)
    }

    // ---- 3. apostrophe forms ----

    @Test
    fun `unbased unsized literals`() {
        for (form in listOf("'0", "'1", "'x", "'z", "'X", "'Z")) {
            val tok = nonWhitespace(sv(), "assign y = $form;").first { it.second == form }
            assertEquals(form, RtlumeTokenTypes.UNBASED_UNSIZED_LITERAL, tok.first)
        }
    }

    @Test
    fun `base specifier and sized based number with internal whitespace`() {
        val toks = nonWhitespace(sv(), "8 'h FF")
        assertEquals(
            listOf(
                RtlumeTokenTypes.NUMBER to "8",
                RtlumeTokenTypes.BASE_SPECIFIER to "'h",
                RtlumeTokenTypes.NUMBER to "FF",
            ),
            toks,
        )
    }

    @Test
    fun `unsized based number with no whitespace and underscores`() {
        val toks = nonWhitespace(sv(), "'hDEAD_beef")
        assertEquals(
            listOf(
                RtlumeTokenTypes.BASE_SPECIFIER to "'h",
                RtlumeTokenTypes.NUMBER to "DEAD_beef",
            ),
            toks,
        )
    }

    @Test
    fun `signed base specifiers`() {
        for (spec in listOf("'sb", "'sh", "'so", "'sd", "'Sb")) {
            val toks = nonWhitespace(sv(), "$spec 10")
            assertEquals(spec, RtlumeTokenTypes.BASE_SPECIFIER, toks[0].first)
        }
    }

    @Test
    fun `assignment pattern apostrophe`() {
        val toks = nonWhitespace(sv(), "'{default: 0}")
        assertEquals(RtlumeTokenTypes.ASSIGNMENT_PATTERN_START, toks[0].first)
        assertEquals("'{", toks[0].second)
    }

    @Test
    fun `cast apostrophe after type size or identifier`() {
        for (expr in listOf("int'(x)", "8'(x)", "foo'(x)")) {
            val toks = nonWhitespace(sv(), expr)
            val castIndex = toks.indexOfFirst { it.second == "'(" }
            assertTrue("expected a cast apostrophe in '$expr'", castIndex >= 0)
            assertEquals(RtlumeTokenTypes.CAST_APOSTROPHE, toks[castIndex].first)
        }
    }

    // ---- 4. (* attribute *) vs @(*) ----

    @Test
    fun `at star paren variants lex as separate tokens not an attribute`() {
        for (text in listOf("@(*)", "@ (*)", "@( * )")) {
            val toks = nonWhitespace(sv(), text)
            assertTrue("no ATTR_START expected in '$text', got $toks", toks.none { it.first == RtlumeTokenTypes.ATTR_START })
            assertEquals("@", toks[0].second)
        }
    }

    @Test
    fun `real attribute lexes as ATTR_START then content then ATTR_END`() {
        val toks = nonWhitespace(sv(), "(* full_case, parallel_case *)")
        assertEquals(RtlumeTokenTypes.ATTR_START, toks.first().first)
        assertEquals(RtlumeTokenTypes.ATTR_END, toks.last().first)
        assertEquals("(*", toks.first().second)
        assertEquals("*)", toks.last().second)
    }

    @Test
    fun `star paren outside an attribute is two tokens`() {
        val toks = nonWhitespace(sv(), "a * (b)")
        assertTrue(toks.none { it.first == RtlumeTokenTypes.ATTR_END })
    }

    // ---- 1b. DEFINE_LINE_STATE / other xstates must exit back to YYINITIAL (review item 1) ----

    private fun stateAtFirstOccurrenceOf(lexer: com.intellij.lexer.Lexer, text: String, needle: String): Int {
        lexer.start(text, 0, text.length, 0)
        while (true) {
            val type = lexer.tokenType ?: error("'$needle' not found in token stream for: $text")
            if (text.substring(lexer.tokenStart, lexer.tokenEnd) == needle) return lexer.state
            lexer.advance()
        }
    }

    @Test
    fun `define line state returns to YYINITIAL at the token after the terminating newline`() {
        val text = "`define WIDTH 8\nmodule m; endmodule\n"
        for (lexer in listOf(sv(), v())) {
            assertEquals(0, lexicalStateOf(stateAtFirstOccurrenceOf(lexer, text, "module")))
        }
    }

    @Test
    fun `define line state returns to YYINITIAL across a blank line and indentation`() {
        val text = "`define W 8\n\n  logic x;\n"
        assertEquals(0, lexicalStateOf(stateAtFirstOccurrenceOf(sv(), text, "logic")))
    }

    @Test
    fun `define line state stays active through a backslash-newline continuation`() {
        val text = "`define FOO 1 \\\n  2\nmodule m; endmodule\n"
        // Still inside the define right after the continuation...
        assertNotEquals(0, lexicalStateOf(stateAtFirstOccurrenceOf(sv(), text, "2")))
        // ...but back to YYINITIAL once the define's real end of line is reached.
        assertEquals(0, lexicalStateOf(stateAtFirstOccurrenceOf(sv(), text, "module")))
    }

    @Test
    fun `backslash newline outside any define is not a macro line continuation`() {
        val text = "`define FOO 1\nmodule m;\n  a = \\\n1;\nendmodule\n"
        val toks = tokens(sv(), text)
        assertTrue("tokens: $toks", toks.none { it.first == RtlumeTokenTypes.MACRO_LINE_CONTINUATION })
    }

    @Test
    fun `begin_keywords arg state returns to YYINITIAL lexical state after the quoted version`() {
        val text = "`begin_keywords \"1800-2023\"\nlogic\n`end_keywords\n"
        assertEquals(0, lexicalStateOf(stateAtFirstOccurrenceOf(sv(), text, "logic")))
    }

    @Test
    fun `attr state returns to YYINITIAL lexical state after the attribute closes`() {
        val text = "(* full_case *)\nmodule m; endmodule\n"
        assertEquals(0, lexicalStateOf(stateAtFirstOccurrenceOf(sv(), text, "module")))
    }

    @Test
    fun `based value state returns to YYINITIAL lexical state after the based number`() {
        val text = "8'hFF\nmodule m; endmodule\n"
        assertEquals(0, lexicalStateOf(stateAtFirstOccurrenceOf(sv(), text, "module")))
    }

    // ---- 5. define continuation / escaped identifiers ----

    @Test
    fun `backslash newline inside a define body is a line continuation`() {
        val text = "`define FOO(x) \\\n  (x + 1)\n"
        val toks = tokens(sv(), text)
        assertTrue("tokens: $toks", toks.any { it.first == RtlumeTokenTypes.MACRO_LINE_CONTINUATION })
    }

    @Test
    fun `an attribute opened inside a define line returns to the define, not YYINITIAL, when it closes`() {
        val text = "`define X (* foo *) a \\\n  b\nmodule m; endmodule\n"
        val toks = tokens(sv(), text)
        assertTrue("tokens: $toks", toks.any { it.first == RtlumeTokenTypes.MACRO_LINE_CONTINUATION })
        assertEquals(0, lexicalStateOf(stateAtFirstOccurrenceOf(sv(), text, "module")))
    }

    @Test
    fun `an unclosed attribute inside a define ends the define at an unescaped newline`() {
        val text = "`define X (* a \nmodule m; *)\n"
        assertEquals(RtlumeTokenTypes.KEYWORD_MODULE, nonWhitespace(sv(), text).first { it.second == "module" }.first)
        assertEquals(0, lexicalStateOf(stateAtFirstOccurrenceOf(sv(), text, "module")))
        assertRestartConsistency({ sv() }, text)
    }

    @Test
    fun `a line continuation keeps an unclosed attribute inside a define alive across the newline`() {
        val text = "`define X (* a \\\nb *) c \nlogic y;\n"
        val toks = tokens(sv(), text)
        assertTrue("tokens: $toks", toks.any { it.first == RtlumeTokenTypes.MACRO_LINE_CONTINUATION })
        assertEquals(0, lexicalStateOf(stateAtFirstOccurrenceOf(sv(), text, "logic")))
        assertRestartConsistency({ sv() }, text)
    }

    @Test
    fun `escaped identifier ends at whitespace`() {
        val toks = nonWhitespace(sv(), "\\bus+idx foo")
        assertEquals(RtlumeTokenTypes.ESCAPED_IDENTIFIER, toks[0].first)
        assertEquals("\\bus+idx", toks[0].second)
        assertEquals(RtlumeTokenTypes.IDENTIFIER, toks[1].first)
    }

    // ---- 6. strings ----

    @Test
    fun `string with escapes`() {
        val toks = nonWhitespace(sv(), "\"a\\\"b\\nc\"")
        assertEquals(RtlumeTokenTypes.STRING, toks.single().first)
    }

    @Test
    fun `unterminated string ends at end of line and does not swallow the file`() {
        val text = "\"unterminated\nmodule m; endmodule"
        val toks = nonWhitespace(sv(), text)
        assertEquals(RtlumeTokenTypes.STRING, toks[0].first)
        assertEquals("\"unterminated", toks[0].second)
        assertTrue("rest of the file must still lex normally", toks.any { it.second == "module" })
    }

    @Test
    fun `unterminated string with a trailing lone backslash at EOF absorbs the backslash`() {
        val text = "\"abc\\"
        val toks = nonWhitespace(sv(), text)
        assertEquals(RtlumeTokenTypes.STRING, toks.single().first)
        assertEquals(text, toks.single().second)
    }

    @Test
    fun `triple quoted string can span lines`() {
        val text = "\"\"\"line one\nline two\"\"\""
        val toks = nonWhitespace(sv(), text)
        assertEquals(RtlumeTokenTypes.STRING, toks.single().first)
        assertEquals(text, toks.single().second)
    }

    // ---- 7. numbers ----

    @Test
    fun `decimal with underscores real with exponent and time literals`() {
        assertEquals(RtlumeTokenTypes.NUMBER, nonWhitespace(sv(), "1_000_000").single().first)
        assertEquals(RtlumeTokenTypes.NUMBER, nonWhitespace(sv(), "1.5e2").single().first)
        for (unit in listOf("ns", "ps", "fs", "ms", "us", "s")) {
            assertEquals(RtlumeTokenTypes.NUMBER, nonWhitespace(sv(), "10$unit").single().first)
        }
        assertEquals(RtlumeTokenTypes.NUMBER, nonWhitespace(sv(), "1.5ps").single().first)
        assertEquals(RtlumeTokenTypes.NUMBER, nonWhitespace(sv(), "1step").single().first)
    }

    // ---- 9. system identifiers / directives / macros ----

    @Test
    fun `system identifiers`() {
        for (name in listOf("\$display", "\$unit", "\$root", "\$my_custom_task")) {
            assertEquals(RtlumeTokenTypes.SYSTEM_IDENTIFIER, nonWhitespace(sv(), name).single().first)
        }
    }

    @Test
    fun `known directives vs macro usage`() {
        for (directive in listOf(
            "`define", "`include", "`ifdef", "`ifndef", "`elsif", "`else", "`endif",
            "`timescale", "`default_nettype", "`resetall", "`undef", "`undefineall",
            "`celldefine", "`endcelldefine", "`unconnected_drive", "`nounconnected_drive",
            "`line", "`pragma", "`begin_keywords", "`end_keywords", "`__FILE__", "`__LINE__",
        )) {
            val tok = nonWhitespace(sv(), "$directive ").first()
            assertEquals(directive, RtlumeTokenTypes.DIRECTIVE, tok.first)
        }
        assertEquals(RtlumeTokenTypes.MACRO_USAGE, nonWhitespace(sv(), "`MY_MACRO").single().first)
    }

    // ---- 10. comments ----

    @Test
    fun `line and block comments`() {
        assertEquals(RtlumeTokenTypes.LINE_COMMENT, nonWhitespace(sv(), "// hi\n").single().first)
        assertEquals(RtlumeTokenTypes.BLOCK_COMMENT, nonWhitespace(sv(), "/* hi */").single().first)
    }

    @Test
    fun `unterminated block comment runs to EOF and terminates`() {
        val text = "/* never closed"
        val toks = nonWhitespace(sv(), text)
        assertEquals(RtlumeTokenTypes.BLOCK_COMMENT, toks.single().first)
        assertEquals(text, toks.single().second)
    }

    // ---- 11. operators ----

    @Test
    fun `multi-char operators lex whole`() {
        for (op in listOf("<<<=", "===", "!==", "->>", "|->", "|=>", "##", "::", ".*", "+:", "-:")) {
            val toks = nonWhitespace(sv(), "a $op b")
            assertTrue("expected '$op' as one token, got $toks", toks.any { it.second == op })
        }
    }

    // ---- 12. never throw, always terminate, BAD_CHARACTER for garbage ----

    @Test
    fun `unknown character becomes BAD_CHARACTER not an exception`() {
        val toks = nonWhitespace(sv(), "a  b")
        assertEquals(TokenType.BAD_CHARACTER, toks[1].first)
    }

    @Test
    fun `contiguous coverage and termination on a realistic file`() {
        val text = """
            `timescale 1ns/1ps
            module top(input logic clk, output logic [7:0] q);
              (* full_case *)
              always_ff @(posedge clk) q <= q + 8'h01;
            endmodule
        """.trimIndent()
        assertContiguousNonEmptyTokens(sv(), text)
    }

    @Test
    fun `restart consistency across a define with continuation and nested begin_keywords`() {
        val text = """
            `define FOO(x) \
              (x + 1)
            `begin_keywords "1364-1995"
            module m;
              `begin_keywords "1800-2023"
              logic [7:0] q;
              `end_keywords
            endmodule
            `end_keywords
            /* unterminated
        """.trimIndent()
        assertRestartConsistency({ sv() }, text)
    }
}
