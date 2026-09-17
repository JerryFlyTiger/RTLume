package dev.rtlume.lang

import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.search.PsiTodoSearchHelper
import dev.rtlume.RtlumePlatformTestCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class RtlumeEditorFeaturesTest : RtlumePlatformTestCase() {

    // ---- folding ----

    private fun buildFoldDescriptors(text: String): Array<com.intellij.lang.folding.FoldingDescriptor> {
        myFixture.configureByText("t.sv", text)
        val document = PsiDocumentManager.getInstance(project).getDocument(myFixture.file)!!
        return RtlumeFoldingBuilder().buildFoldRegions(myFixture.file, document, false)
    }

    fun `test folding collapses multi-line begin end and block comment`() {
        val descriptors = buildFoldDescriptors(
            """
            module top;
                /* a
                   multi
                   line
                   comment */
                initial begin
                    a = 1;
                end
            endmodule
            """.trimIndent(),
        )
        assertTrue(
            "expected a folded block comment region, got ${descriptors.map { it.placeholderText }}",
            descriptors.any { it.placeholderText == "/*...*/" },
        )
        assertTrue(
            "expected a folded begin...end region, got ${descriptors.map { it.placeholderText }}",
            descriptors.any { it.placeholderText == "begin ... end" },
        )
    }

    fun `test folding does not fold single-line regions`() {
        val descriptors = buildFoldDescriptors("module top; initial begin a = 1; end endmodule\n")
        assertTrue(descriptors.isEmpty())
    }

    fun `test folding tolerates unbalanced keywords without throwing`() {
        // Must not throw; there's no matching "end" for "begin" here.
        buildFoldDescriptors(
            """
            module top;
                initial begin
                    a = 1;
            endmodule
            """.trimIndent(),
        )
    }

    fun `test folding placeholder is derived from the actual open and close keyword text`() {
        val descriptors = buildFoldDescriptors(
            """
            module top;
                case (x)
                    1: y = 1;
                endcase
            endmodule
            """.trimIndent(),
        )
        assertTrue(
            "expected a folded module...endmodule region, got ${descriptors.map { it.placeholderText }}",
            descriptors.any { it.placeholderText == "module ... endmodule" },
        )
        assertTrue(
            "expected a folded case...endcase region, got ${descriptors.map { it.placeholderText }}",
            descriptors.any { it.placeholderText == "case ... endcase" },
        )
    }

    fun `test folding nested same-type pairs produces two correctly ranged regions`() {
        val text = """
            module top;
                begin
                    begin
                        a = 1;
                    end
                end
            endmodule
        """.trimIndent()
        val descriptors = buildFoldDescriptors(text)
        val beginEndRegions = descriptors.filter { it.placeholderText == "begin ... end" }.sortedBy { it.range.startOffset }
        assertEquals(2, beginEndRegions.size)

        val outer = beginEndRegions[0]
        val inner = beginEndRegions[1]
        assertTrue(
            "outer region ${outer.range} must contain inner region ${inner.range}",
            outer.range.startOffset < inner.range.startOffset && outer.range.endOffset > inner.range.endOffset,
        )

        val outerBeginOffset = text.indexOf("begin")
        val innerBeginOffset = text.indexOf("begin", outerBeginOffset + 1)
        val innerEndOffset = text.indexOf("end", innerBeginOffset + 1)
        val outerEndOffset = text.indexOf("end", innerEndOffset + 1)
        assertEquals(outerBeginOffset, outer.range.startOffset)
        assertEquals(outerEndOffset + "end".length, outer.range.endOffset)
        assertEquals(innerBeginOffset, inner.range.startOffset)
        assertEquals(innerEndOffset + "end".length, inner.range.endOffset)
    }

    // ---- brace matching ----

    fun `test paren bracket brace matching`() {
        val text = "logic [7:0] a = f(1, 2);"
        myFixture.configureByText("t.sv", text)
        myFixture.editor.caretModel.moveToOffset(text.indexOf('['))
        myFixture.performEditorAction("EditorMatchBrace")
        assertEquals(text.indexOf(']') + 1, myFixture.editor.caretModel.offset)
    }

    fun `test begin end keyword brace matching`() {
        val text = "module top;\n  begin\n    a = 1;\n  end\nendmodule\n"
        myFixture.configureByText("t.sv", text)
        val beginOffset = text.indexOf("begin")
        myFixture.editor.caretModel.moveToOffset(beginOffset)
        myFixture.performEditorAction("EditorMatchBrace")
        val expectedEnd = text.indexOf("end", beginOffset + 1)
        assertEquals(expectedEnd + "end".length, myFixture.editor.caretModel.offset)
    }

    // ---- commenter ----

    fun `test line comment toggle adds prefix`() {
        myFixture.configureByText("t.sv", "logic a;\n")
        myFixture.editor.caretModel.moveToOffset(0)
        myFixture.performEditorAction("CommentByLineComment")
        assertTrue(myFixture.editor.document.text.trimStart().startsWith("//"))
    }

    fun `test line comment toggle removes prefix`() {
        myFixture.configureByText("t.sv", "// logic a;\n")
        myFixture.editor.caretModel.moveToOffset(0)
        myFixture.performEditorAction("CommentByLineComment")
        assertFalse(myFixture.editor.document.text.trimStart().startsWith("//"))
    }

    fun `test block comment toggle`() {
        myFixture.configureByText("t.sv", "logic a;\n")
        myFixture.editor.selectionModel.setSelection(0, myFixture.editor.document.textLength)
        myFixture.performEditorAction("CommentByBlockComment")
        assertTrue(myFixture.editor.document.text.contains("/*"))
        assertTrue(myFixture.editor.document.text.contains("*/"))
    }

    // ---- TODO ----

    fun `test todo search finds TODO in a line comment`() {
        myFixture.configureByText("t.sv", "// TODO: fix this\nlogic a;\n")
        val helper = PsiTodoSearchHelper.getInstance(project)
        val count = helper.getTodoItemsCount(myFixture.file)
        assertTrue("expected at least one TODO item, found $count", count >= 1)
    }

    // ---- color settings page demo text ----

    fun `test color settings demo text has no bad characters`() {
        for (page in listOf(SystemVerilogColorSettingsPage(), VerilogColorSettingsPage())) {
            val highlighter = page.highlighter
            val lexer = highlighter.highlightingLexer
            val text = page.demoText
            lexer.start(text, 0, text.length, 0)
            while (true) {
                val type = lexer.tokenType ?: break
                assertFalse(
                    "demo text for ${page.displayName} produced BAD_CHARACTER at ${lexer.tokenStart}",
                    type == com.intellij.psi.TokenType.BAD_CHARACTER,
                )
                lexer.advance()
            }
        }
    }
}
