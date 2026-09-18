package dev.rtlume.hierarchy

import com.intellij.ide.projectView.TreeStructureProvider
import com.intellij.ide.util.treeView.AbstractTreeNode
import com.intellij.ide.util.treeView.AbstractTreeStructureBase
import com.intellij.ide.util.treeView.NodeDescriptor
import com.intellij.openapi.project.Project

/**
 * PLAN.md §4 M6 開工前偵察: `StructureTreeModel` + `AsyncTreeModel`
 * (`platform/bookmarks/.../BookmarksView.kt:80-81`). Minimal - unlike
 * `BookmarksTreeStructure` this tool window has no `TreeStructureProvider`s
 * to run and no popup-mode child filtering.
 */
class RtlumeHierarchyTreeStructure(project: Project, private val root: AbstractTreeNode<*>) :
    AbstractTreeStructureBase(project) {

    override fun getProviders(): List<TreeStructureProvider>? = null
    override fun getRootElement(): Any = root
    override fun getParentElement(element: Any): Any? = (element as? AbstractTreeNode<*>)?.parent
    override fun createDescriptor(element: Any, parentDescriptor: NodeDescriptor<*>?): NodeDescriptor<*> = element as NodeDescriptor<*>
    override fun commit() = Unit
    override fun hasSomethingToCommit(): Boolean = false
}
