package dev.rtlume.hierarchy

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.ui.HyperlinkLabel
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.tree.AsyncTreeModel
import com.intellij.ui.tree.StructureTreeModel
import com.intellij.ui.tree.TreeVisitor
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.EditSourceOnDoubleClickHandler
import com.intellij.util.Function
import com.intellij.util.concurrency.Invoker
import com.intellij.util.concurrency.ThreadingAssertions
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.components.BorderLayoutPanel
import com.intellij.util.ui.tree.TreeUtil
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import dev.rtlume.lsp.RtlumeLspNotifications
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.project.RtlumeProjectSettingsConfigurable
import dev.rtlume.schematic.SchematicMode
import dev.rtlume.schematic.showDiagram
import org.jetbrains.annotations.TestOnly
import org.jetbrains.concurrency.AsyncPromise
import org.jetbrains.concurrency.Promise
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.tree.TreePath

/**
 * PLAN.md §4 M6 spec 1-5: the "RTLume Hierarchy" tool window's content.
 * Owns the three states (spec 2's two panel-level empty states, plus the
 * tree itself, whose root node reports the third - a failed/timed-out
 * `slang.getScope("")` - as [RtlumeHierarchyErrorNode]) and rebuilds the
 * tree from scratch on every refresh (toolbar action, or
 * [RtlumeHierarchyRefreshListener] after M3a sends a new compilation
 * source) - simplest way to also re-evaluate which of the three states
 * currently applies.
 */
class RtlumeHierarchyPanel(private val project: Project) : BorderLayoutPanel(), Disposable {

    private val cardLayout = CardLayout()
    private val cardPanel = JPanel(cardLayout)
    private var tree: Tree? = null
    private var currentCard: String? = null

    /** Parent of the current tree's Invoker/models, and the ScrollPane holding it: both are released when the tree is replaced or dropped. */
    private var treeDisposable: Disposable? = null
    private var treeScrollPane: JScrollPane? = null

    /**
     * State a restore has been asked to bring back but has not finished yet
     * (children load lazily, so it takes several EDT/background round trips).
     * A refresh that arrives in that window would otherwise collect an
     * almost-empty tree and lose the original state for good, so [buildTree]
     * merges these into whatever it collects from the old tree.
     */
    private var pendingExpanded: List<String> = emptyList()
    private var pendingSelected: String? = null
    private var restorePromise: Promise<*>? = null

    /**
     * The not-yet-settled [selectHierPath] request. [buildTree] replays it on the
     * replacement tree, so a refresh that lands while it is still walking does not lose it.
     * Only touched on the EDT. Deliberately NOT cleared by [disposeTree] (which a rebuild calls).
     */
    private var pendingReveal: Pair<String, AsyncPromise<Boolean?>>? = null

    /** Set by [dispose]: a refresh queued before that must not build a tree under a disposed parent. */
    @Volatile
    private var disposed = false

    /** [TestOnly] seam: settles once the latest restore has finished (successfully or not for each node), so a test can assert after it instead of guessing a wait. */
    @TestOnly
    fun restorePromiseForTest(): Promise<*>? = restorePromise

    /** [TestOnly] seam: true while a [selectHierPath] request has not settled yet. */
    @TestOnly
    internal fun hasPendingRevealForTest(): Boolean = pendingReveal != null

    /** [TestOnly] seam: lets a test keep the disposable of a tree that is about to be replaced and check it was disposed. */
    @TestOnly
    fun currentTreeDisposableForTest(): Disposable? = treeDisposable

    /** [TestOnly] seam: a rebuild that forgets to remove the old ScrollPane grows this by one per refresh. */
    @TestOnly
    fun cardPanelComponentCountForTest(): Int = cardPanel.componentCount

    /** [TestOnly] seam: the fake-server UI tests read the built tree without digging through Swing containment. */
    @TestOnly
    fun currentTree(): Tree? = tree

    /**
     * [TestOnly] seam for PLAN.md §4 M6 第 1 輪冷讀 要修 5: the two
     * panel-level empty states (spec 2) both render as "no tree", so a test
     * that only asserts [currentTree] is null can't tell them apart. Exposes
     * which [CARD_NONE]/[CARD_NO_CLIENT]/[CARD_TREE] is actually showing.
     */
    @TestOnly
    fun currentCardForTest(): String? = currentCard

    init {
        val toolbar = ActionManager.getInstance().createActionToolbar(ActionPlaces.TOOLWINDOW_CONTENT, toolbarActions(), true)
        toolbar.targetComponent = this
        addToTop(toolbar.component)

        cardPanel.add(emptyStateCard(NONE_MESSAGE, showConfigureLink = true), CARD_NONE)
        cardPanel.add(emptyStateCard(NO_CLIENT_MESSAGE, showConfigureLink = false), CARD_NO_CLIENT)
        addToCenter(cardPanel)

        val connection = project.messageBus.connect(this)
        connection.subscribe(
            RtlumeHierarchyRefreshListener.TOPIC,
            RtlumeHierarchyRefreshListener {
                ApplicationManager.getApplication().invokeLater({ refresh() }, { project.isDisposed || disposed })
            },
        )

        refresh()
        project.putUserData(ACTIVE_PANEL_KEY, this)
    }

    override fun dispose() {
        disposed = true
        // Only if still registered as ourselves: a newer panel may have replaced us.
        if (project.getUserData(ACTIVE_PANEL_KEY) === this) project.putUserData(ACTIVE_PANEL_KEY, null)
        settlePendingReveal(null)
    }

    /**
     * External entry point (PLAN.md M17 D1): expands the ancestors of [hierPath] in the current
     * tree, then selects it unconditionally (replacing whatever the user had selected, unlike
     * [restoreState]) and scrolls it into view. Must be called on the EDT.
     *
     * Result of the returned promise:
     * - `true`: the node was found and is now selected.
     * - `false`: the tree is built but has no such path (selection unchanged).
     * - `null`: nothing was selected because the panel is not showing a tree (NONE / no-client card,
     *   or disposed), or this request was superseded by a newer [selectHierPath] call, or the tree
     *   holds only a [RtlumeHierarchyErrorNode] (root load failed; the panel already says so), or
     *   the tree refused the selection (the node is not visible, so it is not selected).
     *
     * If a [refresh] replaces the tree while the request is in flight, it is replayed on the new tree.
     * If the refresh switches to a non-tree card, the request settles with `null`.
     */
    fun selectHierPath(hierPath: String): Promise<Boolean?> {
        ThreadingAssertions.assertEventDispatchThread()
        val t = tree
        if (disposed || t == null || currentCard != CARD_TREE) {
            return AsyncPromise<Boolean?>().also { it.setResult(null) }
        }
        val result = AsyncPromise<Boolean?>()
        val superseded = pendingReveal?.second
        pendingReveal = hierPath to result
        // The field is already the new request: a listener of the old promise may call selectHierPath re-entrantly.
        superseded?.setResult(null)
        if (pendingReveal?.second === result) runReveal(t, hierPath, result)
        return result
    }

    /** Clears the field BEFORE settling, so a listener that re-enters [selectHierPath] keeps its own request. */
    private fun settlePendingReveal(value: Boolean?) {
        val pending = pendingReveal?.second
        pendingReveal = null
        pending?.setResult(value)
    }

    /** True when the (root-less) tree's only top-level row is the [RtlumeHierarchyErrorNode]. */
    private fun showsLoadError(t: Tree): Boolean =
        t.rowCount > 0 && TreeUtil.getAbstractTreeNode(t.getPathForRow(0)) is RtlumeHierarchyErrorNode

    private fun runReveal(t: Tree, hierPath: String, result: AsyncPromise<Boolean?>) {
        TreeUtil.promiseMakeVisible(t, hierPathVisitor(hierPath)).also { promise ->
            promise.onSuccess { path ->
                ApplicationManager.getApplication().invokeLater({
                    // A replaced tree's walk says nothing; buildTree replayed the request on the new one.
                    if (tree !== t || pendingReveal?.second !== result) return@invokeLater
                    TreeUtil.selectPath(t, path)
                    // A selection listener may have re-entered selectHierPath: the field is then someone else's, which is not ours to settle.
                    if (tree !== t || pendingReveal?.second !== result) return@invokeLater
                    // selectPath is a no-op for a path the tree has no bounds for; claiming true then would be a lie.
                    settlePendingReveal(if (t.isPathSelected(path)) true else null)
                }, { project.isDisposed || disposed })
            }
            promise.onError {
                ApplicationManager.getApplication().invokeLater({
                    if (tree !== t || pendingReveal?.second !== result) return@invokeLater
                    settlePendingReveal(if (showsLoadError(t)) null else false)
                }, { project.isDisposed || disposed })
            }
        }
    }

    fun refresh() {
        if (project.isDisposed || disposed) return

        if (RtlumeProjectSettings.getInstance(project).compilationSource == RtlumeCompilationSource.NONE) {
            disposeTree()
            settlePendingReveal(null)
            showCard(CARD_NONE)
            return
        }
        val client = runningClient(project)
        if (client == null) {
            disposeTree()
            settlePendingReveal(null)
            showCard(CARD_NO_CLIENT)
            return
        }
        buildTree(client)
    }

    /** Releases the current tree (if any): its models and Invoker thread, and its ScrollPane in [cardPanel]. */
    private fun disposeTree() {
        treeDisposable?.let { Disposer.dispose(it) }
        treeDisposable = null
        treeScrollPane?.let { cardPanel.remove(it) }
        treeScrollPane = null
        tree = null
        pendingExpanded = emptyList()
        pendingSelected = null
        restorePromise = null
    }

    private fun buildTree(client: LspClient) {
        // Remember what the user had open before the old tree goes away, by hierPath
        // (the only node identity that survives a rebuild - the node objects don't).
        val oldTree = tree
        val collectedExpanded = oldTree?.let { t ->
            TreeUtil.collectExpandedPaths(t)
                .mapNotNull { (TreeUtil.getAbstractTreeNode(it) as? RtlumeHierItemTreeNode)?.hierPath }
        }.orEmpty()
        // A selection the user made on the old tree wins over one still waiting to be restored.
        val selectedPath = selectedItemNode()?.hierPath ?: pendingSelected
        val expandedPaths = (pendingExpanded + collectedExpanded).distinct().sortedBy { it.length }
        disposeTree()

        val disposable = Disposer.newDisposable(this, "RtlumeHierarchyPanel.tree")
        treeDisposable = disposable
        val root = RtlumeHierarchyRootNode(project, client)
        val structure = RtlumeHierarchyTreeStructure(project, root)
        // Item 3 of PLAN.md §4 M6 第 1 輪冷讀: getChildren() only does LSP
        // network I/O (RtlumeHierarchyLspCommands), never touches PSI/VFS, so
        // it doesn't need a read action - the default
        // forBackgroundThreadWithReadAction (Invoker.java:522-524) would take
        // one for no reason on every fetch.
        val model = StructureTreeModel(structure, null, Invoker.forBackgroundThreadWithoutReadAction(disposable), disposable)
        val newTree = Tree(AsyncTreeModel(model, disposable)).apply {
            isRootVisible = false
            EditSourceOnDoubleClickHandler.install(this) { navigateToSelected(requestFocus = true) }
            addKeyListener(
                object : KeyAdapter() {
                    override fun keyPressed(e: KeyEvent) {
                        if (e.keyCode == KeyEvent.VK_ENTER) navigateToSelected(requestFocus = true)
                    }
                },
            )
            PopupHandler.installPopupMenu(this, contextActions(client), ActionPlaces.TOOLWINDOW_CONTENT)
        }
        tree = newTree
        val scrollPane = ScrollPaneFactory.createScrollPane(newTree)
        treeScrollPane = scrollPane
        cardPanel.add(scrollPane, CARD_TREE)
        showCard(CARD_TREE)
        pendingExpanded = expandedPaths
        pendingSelected = selectedPath
        val restore = restoreState(newTree, expandedPaths, selectedPath)
        restorePromise = restore
        if (tree === newTree) pendingReveal?.let { (path, result) -> runReveal(newTree, path, result) }
        restore.onProcessed {
            // The error path of the tree walk can run off the EDT, where [tree] and the pending state must not be touched.
            ApplicationManager.getApplication().invokeLater({
                // A restore for a tree that has since been replaced says nothing about the current one.
                if (tree === newTree) {
                    pendingExpanded = emptyList()
                    pendingSelected = null
                }
            }, { project.isDisposed || disposed })
        }
    }

    /**
     * Re-expands and re-selects by hierPath. Children load lazily, so each
     * promise walks down level by level, expanding as it goes. A node the
     * server no longer reports (e.g. after a top change) cancels its promise
     * (the tree walk finds no match), which is ignored on purpose: nothing to
     * restore there.
     *
     * The selection is only applied if the user has not selected something
     * themselves in the meantime (the walk can take a few server round trips).
     *
     * Returns a promise that succeeds once every individual promise has
     * settled, whatever its outcome.
     */
    private fun restoreState(newTree: Tree, expandedPaths: List<String>, selectedPath: String?): Promise<*> {
        val parts = ArrayList<Promise<*>>()
        for (hierPath in expandedPaths) {
            parts.add(TreeUtil.promiseExpand(newTree, hierPathVisitor(hierPath)))
        }
        if (selectedPath != null) {
            parts.add(
                TreeUtil.promiseMakeVisible(newTree, hierPathVisitor(selectedPath)).then(
                    Function<TreePath, TreePath> { path ->
                        if (newTree.isSelectionEmpty) {
                            TreeUtil.selectPath(newTree, path)
                        }
                        path
                    },
                ),
            )
        }
        val all = AsyncPromise<Unit>()
        if (parts.isEmpty()) {
            all.setResult(Unit)
            return all
        }
        val remaining = AtomicInteger(parts.size)
        for (part in parts) {
            part.onProcessed { if (remaining.decrementAndGet() == 0) all.setResult(Unit) }
        }
        return all
    }

    /** Matches the node at [target] by walking only through its ancestors: `.` or `[` must follow the ancestor's hierPath, so `top.u1` never matches `top.u10`. */
    private fun hierPathVisitor(target: String) = TreeVisitor { path ->
        when (val node = TreeUtil.getAbstractTreeNode(path)) {
            is RtlumeHierarchyRootNode -> TreeVisitor.Action.CONTINUE
            is RtlumeHierItemTreeNode -> hierPathAction(node.hierPath, target)
            else -> TreeVisitor.Action.SKIP_CHILDREN
        }
    }

    private fun showCard(name: String) {
        currentCard = name
        cardLayout.show(cardPanel, name)
    }

    private fun selectedItemNode(): RtlumeHierItemTreeNode? =
        TreeUtil.getAbstractTreeNode(tree?.selectionPath) as? RtlumeHierItemTreeNode

    /** Spec 4: "Enter／雙擊 → slang.showHierLocation({hierPath, takeFocus: true})". */
    private fun navigateToSelected(requestFocus: Boolean) {
        val node = selectedItemNode()
        if (node == null) {
            thisLogger().debug("navigateToSelected: no item node is selected, nothing to navigate to")
            return
        }
        val client = runningClient(project)
        if (client == null) {
            thisLogger().debug("navigateToSelected: no running RTLume LSP client, cannot navigate to ${node.hierPath}")
            return
        }
        doNavigate(node, client, requestFocus)
    }

    private fun doNavigate(node: RtlumeHierItemTreeNode, client: LspClient, requestFocus: Boolean) {
        ApplicationManager.getApplication().executeOnPooledThread {
            RtlumeHierarchyLspCommands.showHierLocation(client, node.hierPath, requestFocus)
        }
    }

    private fun doSetActiveInstance(node: RtlumeHierItemTreeNode, client: LspClient) {
        val hierPath = node.hierPath
        ApplicationManager.getApplication().executeOnPooledThread {
            val ok = RtlumeHierarchyLspCommands.setActiveInstance(client, hierPath)
            if (ok != true) RtlumeLspNotifications.notifySetActiveInstanceFailed(project, hierPath)
        }
    }

    /**
     * Item 2 of PLAN.md §4 M6 第 1 輪冷讀: [LspClientDescriptor.findFileByUri]
     * (`~/Developer/intellij-community` `platform/lsp/src/api/LspClientDescriptor.kt`)
     * percent-decodes the URI before resolving it, unlike
     * `VirtualFileManager.findFileByUrl` - a `declLoc.uri` whose path
     * contains a space (percent-encoded as `%20` per LSP's `DocumentUri`)
     * used to resolve to no file and silently do nothing.
     */
    private fun doGoToDeclaration(node: RtlumeHierItemTreeNode, client: LspClient): Boolean {
        val loc = node.value.declLoc
        if (loc == null) {
            thisLogger().debug("Go to Declaration: ${node.hierPath} has no declLoc")
            return false
        }
        val file = client.descriptor.findFileByUri(loc.uri)
        if (file == null) {
            thisLogger().debug("Go to Declaration: no file found for ${loc.uri} (${node.hierPath})")
            return false
        }
        OpenFileDescriptor(project, file, loc.startLine, loc.startCharacter).navigate(true)
        return true
    }

    /** [TestOnly] seam for the fake-server UI tests (PLAN.md §4 M6 spec 7): avoids driving real Swing mouse/key events. */
    @TestOnly
    fun navigateSelectedNodeForTest(requestFocus: Boolean = true) = navigateToSelected(requestFocus)

    @TestOnly
    fun setActiveInstanceForSelectedNodeForTest() {
        val node = selectedItemNode() ?: return
        val client = runningClient(project) ?: return
        doSetActiveInstance(node, client)
    }

    @TestOnly
    fun goToDeclarationForSelectedNodeForTest(): Boolean {
        val node = selectedItemNode() ?: return false
        val client = runningClient(project) ?: return false
        return doGoToDeclaration(node, client)
    }

    private fun toolbarActions(): DefaultActionGroup = DefaultActionGroup(
        object : AnAction("Refresh", "Reload the design hierarchy", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = refresh()
            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
        },
    )

    /** Spec 4's right-click actions, bound to the [client] the tree was built with. */
    private fun contextActions(client: LspClient): DefaultActionGroup = DefaultActionGroup(contextActionList(client))

    /**
     * The actions of [contextActions], as a list. The test seam reads this instead of the group's children:
     * `ActionGroup.getChildren` is override-only, and verifyPlugin rejects a call to it.
     */
    private fun contextActionList(client: LspClient): List<AnAction> = listOf(
        object : AnAction("Set as Active Instance") {
            override fun actionPerformed(e: AnActionEvent) {
                val node = selectedItemNode()
                if (node == null) {
                    thisLogger().debug("Set as Active Instance: no item node is selected")
                    return
                }
                doSetActiveInstance(node, client)
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = selectedItemNode()?.value?.kind == RtlumeSlangKind.INSTANCE
            }

            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
        },
        object : AnAction("Go to Declaration") {
            override fun actionPerformed(e: AnActionEvent) {
                val node = selectedItemNode()
                if (node == null) {
                    thisLogger().debug("Go to Declaration: no item node is selected")
                    return
                }
                doGoToDeclaration(node, client)
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = selectedItemNode()?.value?.declLoc != null
            }

            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
        },
        diagramAction("Show Schematic", SchematicMode.SCHEMATIC),
        diagramAction("Show State Machines", SchematicMode.FSM),
    )

    /** PLAN.md M23 E3: enabled only on a Module instance with a declName; the top passed on is the declName, not the instName. */
    private fun diagramAction(text: String, mode: SchematicMode): AnAction = object : AnAction(text) {
        override fun actionPerformed(e: AnActionEvent) {
            val top = diagramTopOrNull(selectedItemNode()?.value)
            if (top == null) {
                thisLogger().debug("$text: the selected node is not a Module instance with a declName")
                return
            }
            val start = diagramStartForTest
            if (start == null) showDiagram(project, top, mode) else showDiagram(project, top, mode, start)
        }

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = diagramTopOrNull(selectedItemNode()?.value) != null
        }

        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    }

    /** [TestOnly] seam: receives the diagram task instead of [com.intellij.openapi.progress.ProgressManager.run]; null means the default. */
    @TestOnly
    internal var diagramStartForTest: ((Task.Backgroundable) -> Unit)? = null

    /** [TestOnly] seam: the same actions [contextActions] builds, for tests that drive `update()` / `actionPerformed`. */
    @TestOnly
    fun contextActionsForTest(): List<AnAction> {
        val client = runningClient(project) ?: return emptyList()
        return contextActionList(client)
    }

    private fun emptyStateCard(message: String, showConfigureLink: Boolean): JPanel {
        val panel = JPanel(BorderLayout())
        panel.border = JBUI.Borders.empty(8)
        if (showConfigureLink) {
            val link = HyperlinkLabel(message)
            link.addHyperlinkListener {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, RtlumeProjectSettingsConfigurable::class.java)
            }
            panel.add(link, BorderLayout.NORTH)
        } else {
            panel.add(javax.swing.JLabel(message), BorderLayout.NORTH)
        }
        return panel
    }

    private fun runningClient(project: Project): LspClient? =
        LspClientManager.getInstance(project)
            .getClients(RtlumeLspIntegrationProvider::class.java)
            .firstOrNull { it.state == LspServerState.Running }

    companion object {
        private val ACTIVE_PANEL_KEY = Key.create<RtlumeHierarchyPanel>("dev.rtlume.hierarchy.activePanel")

        /**
         * The panel registered for [project], or null. The registry only remembers the newest constructed panel and
         * is emptied when that panel is disposed, even if an older panel is still alive (production has a single
         * panel). A registered panel that is already marked disposed is not returned. Reading it never creates a
         * panel, content or tool window (PLAN.md M17 D4). Thread-safe; only calling [selectHierPath] needs the EDT.
         */
        fun existingPanel(project: Project): RtlumeHierarchyPanel? = project.getUserData(ACTIVE_PANEL_KEY)?.takeUnless { it.disposed }

        /** [TestOnly] seam: the raw registration, including a panel that is disposed but not cleared (which must not happen). */
        @TestOnly
        internal fun registeredPanelForTest(project: Project): RtlumeHierarchyPanel? = project.getUserData(ACTIVE_PANEL_KEY)

        /** What the restore walk does at a node whose hierPath is [nodeHierPath] when looking for [target]. */
        internal fun hierPathAction(nodeHierPath: String, target: String): TreeVisitor.Action = when {
            nodeHierPath == target -> TreeVisitor.Action.INTERRUPT
            target.startsWith(nodeHierPath) && target[nodeHierPath.length].let { it == '.' || it == '[' } -> TreeVisitor.Action.CONTINUE
            else -> TreeVisitor.Action.SKIP_CHILDREN
        }

        internal const val CARD_NONE = "none"
        internal const val CARD_NO_CLIENT = "no-client"
        internal const val CARD_TREE = "tree"

        const val NONE_MESSAGE = "No compilation source is configured. Click to open project settings."
        const val NO_CLIENT_MESSAGE = "No running RTLume language server connection for this project."
    }
}

/**
 * PLAN.md M23 E3: the top module for Show Schematic / Show State Machines, or null when the node does not qualify.
 * Only a Module instance qualifies; the result is its declName (the module), never its instName.
 */
internal fun diagramTopOrNull(item: RtlumeHierItem?): String? =
    if (item?.kind == RtlumeSlangKind.INSTANCE && item.declKind == RtlumeDeclKind.MODULE) item.declName else null
