package dev.rtlume.hierarchy

import com.intellij.icons.AllIcons
import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.util.treeView.AbstractTreeNode
import com.intellij.openapi.project.Project
import com.intellij.platform.lsp.api.LspClient
import com.intellij.ui.tree.LeafState

/**
 * PLAN.md §4 M6 spec 3: root node - `slang.getScope("")`. A single node
 * wrapping the whole tree (rather than the structure's root element
 * pointing straight at the fetched list) because [getChildren] needs
 * somewhere to report a timeout/null response as the refreshable
 * [RtlumeHierarchyErrorNode] (spec 2's third empty state).
 */
class RtlumeHierarchyRootNode(project: Project, private val client: LspClient) :
    AbstractTreeNode<String>(project, "RTLume Hierarchy") {

    override fun getChildren(): Collection<AbstractTreeNode<*>> {
        val scope = RtlumeHierarchyLspCommands.getScope(client, "") ?: return listOf(RtlumeHierarchyErrorNode(project))
        return scope.map { RtlumeHierItemTreeNode(project, client, "", it) }
    }

    override fun update(presentation: PresentationData) = Unit
}

/** Spec 2: "請求逾時或回 null → 錯誤節點，可以重新整理" - refresh is the tool window's toolbar action, not this node itself. */
class RtlumeHierarchyErrorNode(project: Project) : AbstractTreeNode<String>(project, "error") {
    override fun getChildren(): Collection<AbstractTreeNode<*>> = emptyList()

    override fun update(presentation: PresentationData) {
        presentation.presentableText = "Failed to load hierarchy (request timed out or returned no data). Use Refresh to try again."
        presentation.setIcon(AllIcons.General.Error)
    }
}

/**
 * One `HierItem` in the tree (PLAN.md §4 M6 spec 3). [hierPath] is this
 * node's own path, used for [slang.getScope]/[slang.setActiveInstance]/
 * [slang.showHierLocation] calls scoped to it or its children.
 *
 * Which of the three untagged shapes a [kind] uses decides how children are
 * found (`~/Developer/slang-server` `include/ast/HierarchicalView.h`):
 *  - `Scope`-shaped (`Scope`, `ScopeArray`, `InterfacePort`, `InterfacePortArray`):
 *    children are always embedded, even when empty - there's no `hasChildren`
 *    field on this shape to gate on.
 *  - `Instance`-shaped (`Instance`, `InstanceArray`, `Package`): `hasChildren`
 *    decides whether to show an expand arrow; `children` is embedded when the
 *    server already filled it (root-level top instances, `InstanceArray`),
 *    otherwise fetched lazily via `slang.getScope(hierPath)` on first expand.
 *  - anything else (`Var`-shaped: `Port`, `Param`, `Logic`; and any future/
 *    unknown `kind`): always a leaf.
 *
 * [getLeafState] follows `hasChildren`/`children` only and never sends
 * `slang.getScope` just to draw an expand arrow (PLAN.md M28).
 *
 * No child cache here: `StructureTreeModel` calls [getChildren] at most once
 * per node (never for `LeafState.ALWAYS`) and keeps the result until
 * `invalidate`, which this plugin never calls; a [RtlumeHierarchyPanel.refresh]
 * builds new node objects anyway (PLAN.md M29).
 */
class RtlumeHierItemTreeNode(
    project: Project,
    private val client: LspClient,
    parentPath: String,
    item: RtlumeHierItem,
) : AbstractTreeNode<RtlumeHierItem>(project, item) {

    val hierPath: String = rtlumeHierPath(parentPath, item.instName)

    /** The three child-lookup shapes in the class KDoc; shared by [getChildren] and [getLeafState] so they cannot drift. */
    private enum class Shape { SCOPE, INSTANCE, LEAF }

    private fun shapeOf(kind: RtlumeSlangKind): Shape = when (kind) {
        RtlumeSlangKind.SCOPE, RtlumeSlangKind.SCOPE_ARRAY,
        RtlumeSlangKind.INTERFACE_PORT, RtlumeSlangKind.INTERFACE_PORT_ARRAY,
        -> Shape.SCOPE

        RtlumeSlangKind.INSTANCE, RtlumeSlangKind.INSTANCE_ARRAY, RtlumeSlangKind.PACKAGE -> Shape.INSTANCE

        else -> Shape.LEAF
    }

    /**
     * Decided from [value] alone, never by calling [getChildren]: with
     * `LeafState.DEFAULT` the platform calls [getChildren] to decide whether to
     * draw the expand arrow, which sent `slang.getScope` for every unexpanded
     * lazy instance (PLAN.md M28).
     */
    override fun getLeafState(): LeafState {
        val item = value
        val hasKids = when (shapeOf(item.kind)) {
            Shape.SCOPE -> item.children.isNotEmpty()
            Shape.INSTANCE -> item.hasChildren
            Shape.LEAF -> false
        }
        return if (hasKids) LeafState.NEVER else LeafState.ALWAYS
    }

    override fun getChildren(): Collection<AbstractTreeNode<*>> {
        val item = value
        val childItems = when (shapeOf(item.kind)) {
            Shape.SCOPE -> item.children

            Shape.INSTANCE -> {
                if (!item.hasChildren) {
                    emptyList()
                } else if (item.children.isNotEmpty()) {
                    item.children
                } else {
                    RtlumeHierarchyLspCommands.getScope(client, hierPath) ?: return listOf(RtlumeHierarchyErrorNode(project))
                }
            }

            Shape.LEAF -> emptyList()
        }
        return childItems.map { RtlumeHierItemTreeNode(project, client, hierPath, it) }
    }

    override fun update(presentation: PresentationData) {
        val item = value
        presentation.presentableText = item.instName.ifEmpty { "(unnamed)" }
        presentation.setIcon(iconFor(item.kind))
        val location = listOfNotNull(item.declName, item.type, item.value?.let { "= $it" })
        if (location.isNotEmpty()) {
            presentation.locationString = location.joinToString(" ")
        }
    }

    private fun iconFor(kind: RtlumeSlangKind) = when (kind) {
        RtlumeSlangKind.INSTANCE, RtlumeSlangKind.INSTANCE_ARRAY -> AllIcons.Nodes.Artifact
        RtlumeSlangKind.PACKAGE -> AllIcons.Nodes.Package
        RtlumeSlangKind.SCOPE, RtlumeSlangKind.SCOPE_ARRAY -> AllIcons.Nodes.Folder
        RtlumeSlangKind.INTERFACE_PORT, RtlumeSlangKind.INTERFACE_PORT_ARRAY, RtlumeSlangKind.PORT -> AllIcons.Nodes.Method
        RtlumeSlangKind.PARAM -> AllIcons.Nodes.Parameter
        RtlumeSlangKind.LOGIC -> AllIcons.Nodes.Variable
        RtlumeSlangKind.UNKNOWN -> AllIcons.Nodes.Unknown
    }
}
