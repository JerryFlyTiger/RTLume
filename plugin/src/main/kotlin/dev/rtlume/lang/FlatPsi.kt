package dev.rtlume.lang

import com.intellij.lang.ASTNode
import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiParser
import com.intellij.psi.impl.source.tree.LeafPsiElement
import com.intellij.psi.tree.IElementType

/**
 * M1: consumes every JFlex token as a single flat sequence of leaves under
 * the file root. No nesting, no structure (PLAN.md §2).
 */
object FlatPsiParser : PsiParser {
    override fun parse(root: IElementType, builder: PsiBuilder): ASTNode {
        val marker = builder.mark()
        while (!builder.eof()) {
            builder.advanceLexer()
        }
        marker.done(root)
        return builder.treeBuilt
    }
}

class FlatPsiElement(node: ASTNode) : LeafPsiElement(node.elementType, node.chars)
