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
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.ui.HyperlinkLabel
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.tree.AsyncTreeModel
import com.intellij.ui.tree.StructureTreeModel
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.EditSourceOnDoubleClickHandler
import com.intellij.util.concurrency.Invoker
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.components.BorderLayoutPanel
import com.intellij.util.ui.tree.TreeUtil
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import dev.rtlume.lsp.RtlumeLspNotifications
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.project.RtlumeProjectSettingsConfigurable
import org.jetbrains.annotations.TestOnly
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.JPanel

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
                ApplicationManager.getApplication().invokeLater({ refresh() }, { project.isDisposed })
            },
        )

        refresh()
    }

    override fun dispose() = Unit

    fun refresh() {
        if (project.isDisposed) return

        if (RtlumeProjectSettings.getInstance(project).compilationSource == RtlumeCompilationSource.NONE) {
            showCard(CARD_NONE)
            return
        }
        val client = runningClient(project)
        if (client == null) {
            showCard(CARD_NO_CLIENT)
            return
        }
        buildTree(client)
    }

    private fun buildTree(client: LspClient) {
        val root = RtlumeHierarchyRootNode(project, client)
        val structure = RtlumeHierarchyTreeStructure(project, root)
        // Item 3 of PLAN.md §4 M6 第 1 輪冷讀: getChildren() only does LSP
        // network I/O (RtlumeHierarchyLspCommands), never touches PSI/VFS, so
        // it doesn't need a read action - the default
        // forBackgroundThreadWithReadAction (Invoker.java:522-524) would take
        // one for no reason on every fetch.
        val model = StructureTreeModel(structure, null, Invoker.forBackgroundThreadWithoutReadAction(this), this)
        val newTree = Tree(AsyncTreeModel(model, this)).apply {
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
        cardPanel.add(ScrollPaneFactory.createScrollPane(newTree), CARD_TREE)
        showCard(CARD_TREE)
    }

    private fun showCard(name: String) {
        currentCard = name
        cardLayout.show(cardPanel, name)
    }

    private fun selectedItemNode(): RtlumeHierItemTreeNode? =
        TreeUtil.getAbstractTreeNode(tree?.selectionPath) as? RtlumeHierItemTreeNode

    /** Spec 4: "Enter／雙擊 → slang.showHierLocation({hierPath, takeFocus: true})". */
    private fun navigateToSelected(requestFocus: Boolean) {
        val node = selectedItemNode() ?: return
        val client = runningClient(project) ?: return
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
        val loc = node.value.declLoc ?: return false
        val file = client.descriptor.findFileByUri(loc.uri) ?: return false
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
    private fun contextActions(client: LspClient): DefaultActionGroup = DefaultActionGroup(
        object : AnAction("Set as Active Instance") {
            override fun actionPerformed(e: AnActionEvent) {
                val node = selectedItemNode() ?: return
                doSetActiveInstance(node, client)
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = selectedItemNode()?.value?.kind == RtlumeSlangKind.INSTANCE
            }

            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
        },
        object : AnAction("Go to Declaration") {
            override fun actionPerformed(e: AnActionEvent) {
                val node = selectedItemNode() ?: return
                doGoToDeclaration(node, client)
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = selectedItemNode()?.value?.declLoc != null
            }

            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
        },
    )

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
        internal const val CARD_NONE = "none"
        internal const val CARD_NO_CLIENT = "no-client"
        internal const val CARD_TREE = "tree"

        const val NONE_MESSAGE = "No compilation source is configured. Click to open project settings."
        const val NO_CLIENT_MESSAGE = "No running RTLume language server connection for this project."
    }
}
