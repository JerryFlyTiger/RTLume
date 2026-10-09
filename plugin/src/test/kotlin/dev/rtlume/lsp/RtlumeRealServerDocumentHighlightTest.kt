package dev.rtlume.lsp

import com.intellij.codeInsight.highlighting.HighlightUsagesHandler
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.TextRange

/**
 * PLAN.md M13-5a: documentHighlight against real slang-server, driven through the platform's own
 * path (`HighlightUsagesHandler` -> `LspHighlightUsagesHandlerFactory`, the one an IDE user hits),
 * not a hand-built request. The signal appears on a line with CJK characters before it, which is
 * where a UTF-16 <-> UTF-8 position conversion error would shift the range.
 */
class RtlumeRealServerDocumentHighlightTest : RtlumeHeavyLspTestCase() {

    /** Ranges of the highlighters that `HighlightUsagesHandler.invoke` added, by diffing the markup model. */
    private fun highlightsAddedBy(editor: Editor, action: () -> Unit): List<TextRange> {
        fun snapshot() = editor.markupModel.allHighlighters.map { Triple(it.startOffset, it.endOffset, it.layer) }.toSet()
        val before = snapshot()
        action()
        return editor.markupModel.allHighlighters
            .filter { Triple(it.startOffset, it.endOffset, it.layer) !in before && it.endOffset > it.startOffset }
            .map { TextRange(it.startOffset, it.endOffset) }
            .sortedBy { it.startOffset }
    }

    /**
     * Decoys make the platform's plain-text fallback (whole-word search under the caret) distinguishable
     * from the LSP path: the comment and the same-named signal in `other` match textually but the
     * server answers only with the occurrences inside `top`.
     */
    fun testHighlightsAllOccurrencesIncludingAfterCjkOnSameLine() {
        val text = "module other;\n" +
            "  logic sig_x;\n" +
            "  assign sig_x = 1'b1;\n" +
            "endmodule\n" +
            "module top;\n" +
            "  logic sig_x; // sig_x decoy\n" +
            "  logic [7:0] pad;\n" +
            "  assign pad = {8{1'b0}}; /* 中文 */ assign sig_x = 1'b1;\n" +
            "  always_comb begin\n" +
            "    if (sig_x) pad = 8'd1;\n" +
            "  end\n" +
            "endmodule\n"
        val psiFile = myFixture.addFileToProject("hl_top.sv", text)
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val editor = myFixture.editor
        val topStart = text.indexOf("module top;")
        val decoyComment = text.indexOf("// sig_x decoy")
        val expected = Regex("sig_x").findAll(text)
            .filter { it.range.first > topStart && it.range.first != decoyComment + 3 }
            .map { TextRange(it.range.first, it.range.last + 1) }.toList()
        assertEquals(3, expected.size)
        assertEquals("textual matches incl. decoys", 6, Regex("sig_x").findAll(text).count())
        // The caret sits on the occurrence that has CJK characters earlier on the same line.
        val cjkLine = text.lines().single { "中文" in it }
        assertTrue(cjkLine.indexOf("中文") in 0 until cjkLine.indexOf("sig_x"))
        val caretOffset = text.indexOf(cjkLine) + cjkLine.indexOf("sig_x") + 1

        editor.caretModel.moveToOffset(caretOffset)
        val ranges = highlightsAddedBy(editor) {
            HighlightUsagesHandler.invoke(project, editor, psiFile)
        }

        assertEquals("highlight count: $ranges", 3, ranges.size)
        for (range in ranges) {
            assertEquals("range $range text", "sig_x", editor.document.getText(range))
        }
        assertEquals(expected, ranges)
    }

    /**
     * Positive control first (the pipeline is alive for this file), then non-identifier positions must
     * add no highlighter and return well under the platform's 10 s request timeout (which would return
     * null and only log). Existing highlights are cleared before each probe so the before/after diff
     * starts clean: a probe that re-added the control's ranges would otherwise be hidden by the diff.
     */
    fun testCaretOnWhitespaceDoesNotThrowOrHang() {
        val text = "module top;\n  logic sig_y;\n\n  assign sig_y = 1'b0;\nendmodule\n"
        val psiFile = myFixture.addFileToProject("hl_ws.sv", text)
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val editor = myFixture.editor

        editor.caretModel.moveToOffset(text.indexOf("sig_y") + 1)
        val control = highlightsAddedBy(editor) {
            HighlightUsagesHandler.invoke(project, editor, psiFile)
        }
        val expected = Regex("sig_y").findAll(text).map { TextRange(it.range.first, it.range.last + 1) }.toList()
        assertEquals("positive control for sig_y", expected, control)

        // Blank line, then the `module` keyword: neither is an identifier.
        for (offset in listOf(text.indexOf("\n\n") + 1, 2)) {
            myFixture.performEditorAction(IdeActions.ACTION_EDITOR_ESCAPE)
            val lingering = editor.markupModel.allHighlighters.map { TextRange(it.startOffset, it.endOffset) }.filter { it in control }
            assertEquals("Escape must clear the previous highlights", emptyList<TextRange>(), lingering)
            editor.caretModel.moveToOffset(offset)
            val started = System.nanoTime()
            val ranges = highlightsAddedBy(editor) {
                HighlightUsagesHandler.invoke(project, editor, psiFile)
            }
            val seconds = (System.nanoTime() - started) / 1_000_000_000
            assertTrue("highlight request at offset $offset took ${seconds}s", seconds < 8)
            assertEquals("unexpected highlights at offset $offset", emptyList<TextRange>(), ranges)
        }
    }
}
