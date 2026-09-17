package dev.rtlume.lang

import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.util.LexerEditorHighlighter
import com.intellij.openapi.editor.impl.DocumentImpl
import dev.rtlume.RtlumePlatformTestCase
import org.junit.Assert.assertEquals

/**
 * PLAN.md §4 M1: apply a sequence of document edits to an
 * `EditorHighlighter` and, after each edit, assert its incremental token
 * stream matches a freshly created highlighter over the same text -- i.e.
 * the packed `` `begin_keywords ``/lexical state really does make
 * incremental relexing correct, not just a from-scratch lex.
 */
class RtlumeIncrementalHighlightingTest : RtlumePlatformTestCase() {

    private fun newHighlighter(): LexerEditorHighlighter =
        LexerEditorHighlighter(RtlumeSyntaxHighlighter(RtlumeKeywords.SYSTEM_VERILOG_DEFAULT), scheme())

    private fun scheme() = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance().globalScheme

    private fun dumpHighlighter(highlighter: LexerEditorHighlighter, text: CharSequence): String {
        val iterator = highlighter.createIterator(0)
        val sb = StringBuilder()
        while (!iterator.atEnd()) {
            sb.append(iterator.start).append(',').append(iterator.end).append(':').append(iterator.tokenType).append('\n')
            iterator.advance()
        }
        return sb.toString()
    }

    private fun assertMatchesFreshHighlighter(document: DocumentImpl, incremental: LexerEditorHighlighter, label: String) {
        val fresh = newHighlighter()
        fresh.setText(document.charsSequence)
        assertEquals("mismatch after: $label", dumpHighlighter(fresh, document.charsSequence), dumpHighlighter(incremental, document.charsSequence))
    }

    fun `test sequence of edits keeps incremental highlighting consistent`() {
        val initialText = """
            `begin_keywords "1364-2001"
            module top;
              logic a;
            endmodule
            `end_keywords
            logic b;
        """.trimIndent()

        val document = DocumentImpl(initialText)
        val highlighter = newHighlighter()
        highlighter.setText(document.charsSequence)
        val editor = EditorFactory.getInstance().createViewer(document, project) as com.intellij.openapi.editor.ex.EditorEx
        try {
            editor.highlighter = highlighter
            assertMatchesFreshHighlighter(document, highlighter, "initial")

            // 1. typing inside a `begin_keywords "1364-2001"` region
            run {
                val offset = document.text.indexOf("logic a") + "logic ".length
                com.intellij.openapi.command.WriteCommandAction.writeCommandAction(project).run<RuntimeException> {
                    document.insertString(offset, "renamed_")
                }
                assertMatchesFreshHighlighter(document, highlighter, "typing inside begin_keywords region")
            }

            // 2. typing just outside it
            run {
                val offset = document.text.indexOf("logic b")
                com.intellij.openapi.command.WriteCommandAction.writeCommandAction(project).run<RuntimeException> {
                    document.insertString(offset, "int c; ")
                }
                assertMatchesFreshHighlighter(document, highlighter, "typing outside begin_keywords region")
            }

            // 3. inserting a new `begin_keywords` line above existing code
            run {
                val offset = 0
                com.intellij.openapi.command.WriteCommandAction.writeCommandAction(project).run<RuntimeException> {
                    document.insertString(offset, "`begin_keywords \"1800-2023\"\n")
                }
                assertMatchesFreshHighlighter(document, highlighter, "inserting a new begin_keywords line above")
            }

            // 4. deleting an `end_keywords` line
            run {
                val text = document.text
                val start = text.indexOf("`end_keywords")
                val end = text.indexOf('\n', start) + 1
                com.intellij.openapi.command.WriteCommandAction.writeCommandAction(project).run<RuntimeException> {
                    document.deleteString(start, end)
                }
                assertMatchesFreshHighlighter(document, highlighter, "deleting an end_keywords line")
            }

            // 5. opening a /* that is never closed
            run {
                val offset = document.text.length
                com.intellij.openapi.command.WriteCommandAction.writeCommandAction(project).run<RuntimeException> {
                    document.insertString(offset, "\n/* never closed")
                }
                assertMatchesFreshHighlighter(document, highlighter, "opening an unterminated block comment")
            }
        } finally {
            EditorFactory.getInstance().releaseEditor(editor)
        }
    }
}
