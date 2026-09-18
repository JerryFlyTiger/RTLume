package dev.rtlume.lsp

import dev.rtlume.lang.SystemVerilogFileType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain-JUnit tests for [computeIndexKeys] (PLAN.md §4 M2 未解決事項 4): pure
 * function from source text to index keys, no IDE fixture needed - same
 * pattern as [dev.rtlume.lang.RtlumeLexerTest].
 */
class RtlumeUnitScopeIndexTest {
    private fun keys(text: String) = computeIndexKeys(text, SystemVerilogFileType)

    @Test
    fun `define directive is indexed as a macro`() {
        assertEquals(setOf("macro:WIDTH"), keys("`define WIDTH 8\n"))
    }

    @Test
    fun `macro in a comment or string is not indexed`() {
        assertTrue(keys("// `define WIDTH 8\n").isEmpty())
        assertTrue(keys("string s = \"`define WIDTH 8\";\n").isEmpty())
    }

    @Test
    fun `define inside a module is still indexed since macros are global`() {
        assertEquals(setOf("macro:WIDTH"), keys("module m;\n`define WIDTH 8\nendmodule\n"))
    }

    @Test
    fun `typedef at compilation unit scope is indexed`() {
        assertEquals(setOf("unit:byte_t"), keys("typedef logic [7:0] byte_t;\n"))
    }

    @Test
    fun `typedef struct at compilation unit scope is indexed by its trailing name`() {
        assertEquals(setOf("unit:point_t"), keys("typedef struct packed { logic [7:0] x; logic [7:0] y; } point_t;\n"))
    }

    @Test
    fun `typedef inside a module is not indexed as unit scope`() {
        assertTrue(keys("module m;\n  typedef logic [7:0] byte_t;\nendmodule\n").isEmpty())
    }

    @Test
    fun `typedef inside a package is not indexed as unit scope`() {
        assertTrue(keys("package p;\n  typedef logic [7:0] byte_t;\nendpackage\n").isEmpty())
    }

    @Test
    fun `typedef inside a class is not indexed as unit scope`() {
        assertTrue(keys("class c;\n  typedef int my_int_t;\nendclass\n").isEmpty())
    }

    @Test
    fun `localparam at compilation unit scope is indexed`() {
        assertEquals(setOf("unit:WIDTH"), keys("localparam WIDTH = 8;\n"))
    }

    @Test
    fun `parameter at compilation unit scope is indexed`() {
        assertEquals(setOf("unit:WIDTH"), keys("parameter WIDTH = 8;\n"))
    }

    @Test
    fun `multi-name localparam list indexes every name`() {
        assertEquals(setOf("unit:A", "unit:B", "unit:C"), keys("localparam A = 1, B = 2, C = 3;\n"))
    }

    @Test
    fun `localparam with a user type name still resolves to the declared name`() {
        assertEquals(setOf("unit:W"), keys("localparam my_type_t W = 8;\n"))
    }

    @Test
    fun `localparam without initializer still resolves to the declared name`() {
        assertEquals(setOf("unit:W"), keys("localparam int W;\n"))
    }

    @Test
    fun `localparam inside a module is not indexed as unit scope`() {
        assertTrue(keys("module m;\n  localparam WIDTH = 8;\nendmodule\n").isEmpty())
    }

    @Test
    fun `localparam inside a nested design element is not indexed as unit scope`() {
        val text = """
            package p;
              class c;
                localparam int W = 8;
              endclass
            endpackage
        """.trimIndent()
        assertTrue(keys(text).isEmpty())
    }

    @Test
    fun `unit scope after a design element closes is indexed again`() {
        val text = "module m;\nendmodule\nlocalparam WIDTH = 8;\n"
        assertEquals(setOf("unit:WIDTH"), keys(text))
    }

    @Test
    fun `macro default expression comma does not split a localparam list early`() {
        // Function-call-shaped default value inside the parens must not be
        // mistaken for the list's own top-level comma.
        assertEquals(setOf("unit:A"), keys("localparam int A = f(1, 2);\n"))
    }

    @Test
    fun `plain assignment is not mistaken for a parameter or typedef`() {
        assertFalse(keys("assign foo = WIDTH;\n").contains("unit:WIDTH"))
    }

    @Test
    fun `keyed assignment pattern value is not mistaken for a declared name`() {
        // '{ ... } is closed by a plain '}', which BRACKET_CLOSE already
        // counts; if '{ itself weren't counted as an open bracket, depth
        // would go negative and THRESH_DEFAULT (a referenced value, not a
        // declaration) would wrongly get indexed as unit:THRESH_DEFAULT.
        assertEquals(
            setOf("unit:CFG"),
            keys("localparam config_t CFG = '{mode: MODE_A, threshold: THRESH_DEFAULT};\n"),
        )
    }

    @Test
    fun `nested keyed assignment pattern still resolves to the outer declared name`() {
        assertEquals(
            setOf("unit:C"),
            keys("localparam cfg_t C = '{a: '{x: FOO, y: BAR}, b: BAZ};\n"),
        )
    }

    @Test
    fun `assignment pattern in the middle of a multi-name list does not disturb the next name`() {
        assertEquals(
            setOf("unit:A", "unit:B"),
            keys("localparam cfg_t A = '{p: FOO, q: BAR}, B = 1;\n"),
        )
    }

    @Test
    fun `cast apostrophe depth is symmetric at the top level`() {
        // Not a bug reproduction: at depth 0 the `maxOf(0, depth - 1)` clamp
        // happens to absorb the unmatched ')', so dropping CAST_APOSTROPHE
        // from BRACKET_OPEN would not change this case. Kept to lock in the
        // simple shape; the nested test below is the one that actually
        // detects that mutation.
        assertEquals(
            setOf("unit:A", "unit:C"),
            keys("localparam int A = int'(B), C = 1;\n"),
        )
    }

    @Test
    fun `cast apostrophe inside an assignment pattern does not leak the next value`() {
        // The clamp only hides an uncounted '( while depth is already 0.
        // Nested one level deep it cannot: without CAST_APOSTROPHE in
        // BRACKET_OPEN the ')' drops depth 1 -> 0, so the following ',' is
        // read as a top-level list separator and BAR (a referenced value)
        // wrongly ends up indexed as unit:BAR.
        assertEquals(
            setOf("unit:C"),
            keys("localparam cfg_t C = '{a: int'(FOO), b: BAR};\n"),
        )
    }
}
