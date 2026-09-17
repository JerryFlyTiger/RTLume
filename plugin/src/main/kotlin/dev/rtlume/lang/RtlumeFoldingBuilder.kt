package dev.rtlume.lang

import com.intellij.lang.ASTNode
import com.intellij.lang.folding.FoldingBuilderEx
import com.intellij.lang.folding.FoldingDescriptor
import com.intellij.openapi.editor.Document
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.tree.IElementType

/**
 * Works purely off the flat token stream (PLAN.md §2: no grammar to build a
 * tree from). Folds the paired structural keywords and block comments when
 * they span multiple lines. A simple stack matches opens to closes;
 * mismatched/unbalanced input is tolerated (unmatched opens are just left on
 * the stack and never folded, unmatched closes are ignored) rather than
 * throwing.
 */
class RtlumeFoldingBuilder : FoldingBuilderEx() {
    override fun buildFoldRegions(root: PsiElement, document: Document, quick: Boolean): Array<FoldingDescriptor> {
        val descriptors = mutableListOf<FoldingDescriptor>()
        val rootNode = root.node
        val stack = ArrayDeque<Pair<IElementType, PsiElement>>()

        var child = root.firstChild
        while (child != null) {
            val type = child.node.elementType
            when {
                RtlumeTokenTypes.PAIR_OPEN_TO_CLOSE.containsKey(type) -> stack.addLast(type to child)
                isCloseKeyword(type) -> {
                    val openIndex = stack.indexOfLast { (openType, _) -> RtlumeTokenTypes.PAIR_OPEN_TO_CLOSE[openType] == type }
                    if (openIndex >= 0) {
                        val (_, openElement) = stack[openIndex]
                        while (stack.size > openIndex) stack.removeLast()
                        addRegion(
                            descriptors,
                            rootNode,
                            document,
                            openElement.textRange.startOffset,
                            child.textRange.endOffset,
                            openElement.text,
                            child.text,
                        )
                    }
                    // Unmatched close: ignore, don't throw.
                }
                type == RtlumeTokenTypes.BLOCK_COMMENT -> {
                    addRegion(descriptors, rootNode, document, child.textRange.startOffset, child.textRange.endOffset, "/*", "*/")
                }
            }
            child = child.nextSibling
        }
        // Unmatched opens left on the stack: nothing to fold, left alone.
        return descriptors.toTypedArray()
    }

    private fun isCloseKeyword(type: IElementType): Boolean = RtlumeTokenTypes.PAIR_OPEN_TO_CLOSE.containsValue(type)

    private fun addRegion(
        descriptors: MutableList<FoldingDescriptor>,
        rootNode: ASTNode,
        document: Document,
        startOffset: Int,
        endOffset: Int,
        openPlaceholder: String,
        closePlaceholder: String,
    ) {
        if (startOffset >= endOffset || endOffset > document.textLength) return
        val startLine = document.getLineNumber(startOffset)
        val endLine = document.getLineNumber(endOffset)
        if (startLine == endLine) return // only fold multi-line regions
        val placeholder = if (openPlaceholder == "/*") "/*...*/" else "$openPlaceholder ... $closePlaceholder"
        descriptors += FoldingDescriptor(rootNode, TextRange(startOffset, endOffset), null, placeholder)
    }

    override fun getPlaceholderText(node: ASTNode): String = "..."

    override fun isCollapsedByDefault(node: ASTNode): Boolean = false
}
