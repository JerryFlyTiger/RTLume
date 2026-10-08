package dev.rtlume.run.iverilog

import com.intellij.psi.PsiElement
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import dev.rtlume.lang.RtlumeTokenTypes

/**
 * Lexer-level detection of a module with no ports (PLAN.md §4 M13-3 spec 1):
 * `module tb;`, `module tb();`, `module tb #(...) ();` and the
 * `macromodule` forms - a testbench-shaped module that can be run on its own.
 * PSI is flat, so this only walks sibling leaves; it never touches the LSP.
 */
object RtlumePortlessModule {

    /** Returns the module name if [element] is the name token of a portless `module`/`macromodule`, else null. */
    fun nameOf(element: PsiElement): String? {
        if (element.firstChild != null) return null
        if (element.node?.elementType != RtlumeTokenTypes.IDENTIFIER) return null

        // Backward: [extern] module|macromodule [automatic|static] NAME
        var prev = prevMeaningful(element) ?: return null
        if (isLifetime(prev)) prev = prevMeaningful(prev) ?: return null
        if (!isType(prev, RtlumeTokenTypes.KEYWORD_MODULE) && !isType(prev, RtlumeTokenTypes.KEYWORD_MACROMODULE)) return null
        // Only a module name needs the (backward) `define scan.
        if (insideDefine(element)) return null
        val beforeModule = prevMeaningful(prev)
        if (beforeModule != null && isType(beforeModule, RtlumeTokenTypes.KEYWORD) && beforeModule.text == "extern") return null

        // Forward: [#( ... )] ( ";" | "(" ")" ";" )
        var next = nextMeaningful(element) ?: return null
        if (next.text == "#") {
            val open = nextMeaningful(next) ?: return null
            if (!isType(open, RtlumeTokenTypes.LPAREN)) return null
            var depth = 1
            var cursor: PsiElement = open
            while (depth > 0) {
                cursor = nextMeaningful(cursor) ?: return null
                // The lexer folds `'(` into one CAST_APOSTROPHE token, which still opens a paren.
                if (isType(cursor, RtlumeTokenTypes.LPAREN) || isType(cursor, RtlumeTokenTypes.CAST_APOSTROPHE)) depth++
                if (isType(cursor, RtlumeTokenTypes.RPAREN)) depth--
            }
            next = nextMeaningful(cursor) ?: return null
        }
        if (isType(next, RtlumeTokenTypes.LPAREN)) {
            val close = nextMeaningful(next) ?: return null
            if (!isType(close, RtlumeTokenTypes.RPAREN)) return null
            next = nextMeaningful(close) ?: return null
        }
        if (next.text != ";") return null
        return element.text
    }

    /** True when a `define directive sits earlier on the same logical line (`\` continuations included). */
    private fun insideDefine(element: PsiElement): Boolean {
        var cursor = PsiTreeUtil.prevLeaf(element)
        while (cursor != null) {
            val type = cursor.node?.elementType
            if (type == RtlumeTokenTypes.DIRECTIVE && cursor.text == "`define") return true
            if (type == RtlumeTokenTypes.WHITE_SPACE && cursor.text.contains('\n')) return false
            cursor = PsiTreeUtil.prevLeaf(cursor)
        }
        return false
    }

    private fun isType(element: PsiElement, type: IElementType): Boolean = element.node?.elementType == type

    private fun isLifetime(element: PsiElement): Boolean =
        isType(element, RtlumeTokenTypes.KEYWORD) && (element.text == "automatic" || element.text == "static")

    private fun isTrivia(element: PsiElement): Boolean {
        val type = element.node?.elementType ?: return false
        return type == RtlumeTokenTypes.WHITE_SPACE || RtlumeTokenTypes.COMMENTS.contains(type)
    }

    private fun prevMeaningful(element: PsiElement): PsiElement? {
        var cursor = PsiTreeUtil.prevLeaf(element)
        while (cursor != null && isTrivia(cursor)) cursor = PsiTreeUtil.prevLeaf(cursor)
        return cursor
    }

    private fun nextMeaningful(element: PsiElement): PsiElement? {
        var cursor = PsiTreeUtil.nextLeaf(element)
        while (cursor != null && isTrivia(cursor)) cursor = PsiTreeUtil.nextLeaf(cursor)
        return cursor
    }
}
