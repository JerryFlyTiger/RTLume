package dev.rtlume.hierarchy

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.Notification
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.progress.Task
import com.intellij.testFramework.TestActionEvent
import dev.rtlume.schematic.RtlumeSchematicState
import dev.rtlume.schematic.SchematicTask
import com.intellij.notification.Notifications
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Computable
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowEP
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.tree.LeafState
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.tree.TreeUtil
import dev.rtlume.lsp.RtlumeFakeServerLspTestCase
import dev.rtlume.lsp.RtlumeLspClientDescriptor
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import dev.rtlume.lsp.RtlumeLspNotifications
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeCompilationSourceSync
import dev.rtlume.project.RtlumeProjectSettings
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.jsonrpc.RemoteEndpoint
import org.jetbrains.concurrency.Promise
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import javax.swing.tree.DefaultTreeSelectionModel
import javax.swing.tree.TreePath

/**
 * PLAN.md §4 M6 spec 7 "假 server" scenarios: an in-process
 * [dev.rtlume.lsp.RtlumeFakeLspServer] stands in for slang-server, its
 * `executeCommand` responses configured per command name
 * ([dev.rtlume.lsp.RtlumeFakeLspServer.executeCommandResponses], spec 6).
 */
/** Compares [request]'s arguments against JSON, not raw types - the fake server's own `executeCommand` may deserialize `Object`-typed args as lsp4j `JsonElement`s rather than plain Kotlin types (the same asymmetry [RtlumeHierarchyLspCommands]'s KDoc documents for responses). */
private val TEST_GSON = GsonBuilder().create()

class RtlumeHierarchyFakeServerTest : RtlumeFakeServerLspTestCase() {

    /**
     * PLAN.md §4 M6 CI-only flake (35475251022): [RtlumeLspClientDescriptor]'s
     * `serverInitialized` dispatches [RtlumeCompilationSourceSync.onServerInitialized]
     * onto a pooled thread, and that call only publishes
     * [RtlumeHierarchyRefreshListener.TOPIC] *after* its `sendRequestSync`
     * round trip completes - so waiting merely for the LSP client to open the
     * file (as this used to) races that pooled thread. On a slow-enough
     * runner (CI's 4-vCPU box, never this Mac) [RtlumeHierarchyPanel]'s
     * constructor - and this test's [waitForNodeNamed]/[selectNodeNamed] -
     * can finish first, and the refresh topic's later publish then rebuilds the
     * tree out from under the test (`RtlumeHierarchyPanel.kt:80-88,108-132`
     * reassigns the `tree` field to a brand-new `Tree` whose selection is
     * empty). Subscribing here and waiting on the actual publish - not on
     * [RtlumeFakeLspServer.executeCommandRequests] merely containing the
     * request, which the fake server records *before* the refresh topic is
     * published - closes that window; the trailing
     * [PlatformTestUtil.dispatchAllEventsInIdeEventQueue] drains the
     * `invokeLater` the topic's own listener queues
     * ([RtlumeHierarchyPanel]'s `init`) before any panel gets constructed.
     */
    private fun openTopFileAndWaitForClient(): com.intellij.openapi.vfs.VirtualFile {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        RtlumeProjectSettings.getInstance(project).topFile = psiFile.virtualFile.path

        val refreshPublished = AtomicBoolean(false)
        project.messageBus.connect(testRootDisposable).subscribe(
            RtlumeHierarchyRefreshListener.TOPIC,
            RtlumeHierarchyRefreshListener { refreshPublished.set(true) },
        )

        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        PlatformTestUtil.waitWithEventsDispatching(
            "expected the initial compilation source sync to publish RtlumeHierarchyRefreshListener.TOPIC",
            { refreshPublished.get() },
            15,
        )
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        return psiFile.virtualFile
    }

    private fun nodeNamed(tree: Tree, instName: String): RtlumeHierItemTreeNode? {
        for (row in 0 until tree.rowCount) {
            val node = TreeUtil.getAbstractTreeNode(tree.getPathForRow(row)) as? RtlumeHierItemTreeNode
            if (node?.value?.instName == instName) return node
        }
        return null
    }

    /**
     * Polls rather than checking [Tree.getRowCount] once: `AsyncTreeModel`
     * shows a transient "loading" placeholder row while the background
     * fetch is in flight (PLAN.md §4 M6 開工前偵察: "載入中節點內建"), which
     * satisfies a plain row-count check without the real node being there
     * yet.
     *
     * Re-reads [RtlumeHierarchyPanel.currentTree] on every poll instead of
     * holding a single captured [Tree] (CI-only flake 35475251022): if the
     * panel rebuilds its tree mid-wait
     * ([RtlumeHierarchyPanel.buildTree] reassigns the field), a node found
     * on a since-discarded [Tree] would be useless - production code
     * ([RtlumeHierarchyPanel.selectedItemNode]) only ever reads the current
     * one.
     */
    private fun waitForNodeNamed(panel: RtlumeHierarchyPanel, instName: String): RtlumeHierItemTreeNode {
        var found: RtlumeHierItemTreeNode? = null
        PlatformTestUtil.waitWithEventsDispatching(
            "no node named \"$instName\" ever appeared in the tree",
            {
                found = panel.currentTree()?.let { nodeNamed(it, instName) }
                found != null
            },
            15,
        )
        return found!!
    }

    /**
     * Returns the [Tree] the selection was actually made on, so callers can
     * [assertSame] it against [RtlumeHierarchyPanel.currentTree] right
     * before driving an action - a mismatch there means the panel rebuilt
     * its tree between selection and the action, which used to fail as a
     * misleading 15s "the fake server never received ..." timeout instead.
     */
    private fun selectNodeNamed(panel: RtlumeHierarchyPanel, instName: String): Tree {
        waitForNodeNamed(panel, instName)
        val tree = panel.currentTree()!!
        for (row in 0 until tree.rowCount) {
            val path = tree.getPathForRow(row)
            val node = TreeUtil.getAbstractTreeNode(path) as? RtlumeHierItemTreeNode
            if (node?.value?.instName == instName) {
                tree.selectionPath = path
                return tree
            }
        }
        fail("no node named \"$instName\" in the visible tree")
        error("unreachable")
    }

    /** PLAN.md §4 M6 第 1 輪冷讀 要修 5: pins which of the two empty-state cards this scenario shows, not just "no tree". */
    fun testNoneCompilationSourceShowsEmptyStateWithoutTree() {
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.NONE
        val panel = newPanel()
        assertNull("no client is running and no compilation source is set - the tree must never be built", panel.currentTree())
        assertEquals(RtlumeHierarchyPanel.CARD_NONE, panel.currentCardForTest())
    }

    /** PLAN.md §4 M6 第 1 輪冷讀 要修 5: distinct from [testNoneCompilationSourceShowsEmptyStateWithoutTree] - a compilation source is set, but no client is running. */
    fun testNoRunningClientShowsEmptyStateWithoutTree() {
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        RtlumeProjectSettings.getInstance(project).topFile = "/does/not/matter.sv"
        val panel = newPanel()
        assertNull(panel.currentTree())
        assertEquals(RtlumeHierarchyPanel.CARD_NO_CLIENT, panel.currentCardForTest())
    }

    fun testRootNodeRendersGetScopeResult() {
        fakeServer.executeCommandResponses = mapOf(
            "slang.getScope" to JsonParser.parseString(
                """[{"kind":"Instance","instName":"top","declName":"top","declKind":"Module","hasChildren":true,"children":[]},
                    {"kind":"Package","instName":"pkg","declName":"pkg","declKind":"Package"}]""",
            ),
        )
        openTopFileAndWaitForClient()

        val panel = newPanel()

        assertNotNull("expected a root-level \"top\" instance node", waitForNodeNamed(panel, "top"))
        assertNotNull("expected a root-level \"pkg\" package node", waitForNodeNamed(panel, "pkg"))
        assertTrue(
            "expected slang.getScope(\"\") among the fake server's requests",
            fakeServer.executeCommandRequests.any {
                it.command == "slang.getScope" && TEST_GSON.toJsonTree(it.arguments) == TEST_GSON.toJsonTree(listOf(""))
            },
        )
    }

    fun testExpandingInstanceFetchesChildrenOnlyOnce() {
        fakeServer.executeCommandResponses = mapOf(
            "slang.getScope" to JsonParser.parseString(
                """[{"kind":"Instance","instName":"top","declName":"top","declKind":"Module","hasChildren":true,"children":[]}]""",
            ),
        )
        openTopFileAndWaitForClient()

        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val tree = panel.currentTree()!!

        // Single explicit row expand, not PlatformTestUtil.expandAll: the fake
        // server's response is configured per *command name* only (spec 6), so
        // expanding "top" gets back the same single-"top"-instance shape again
        // - expandAll's unbounded recursion would keep "discovering" another
        // expandable "top" forever.
        PlatformTestUtil.expand(tree, 0)
        PlatformTestUtil.waitWithEventsDispatching(
            "expected a second slang.getScope request after expanding \"top\"",
            { fakeServer.executeCommandRequests.count { it.command == "slang.getScope" } >= 2 },
            15,
        )
        val afterFirstExpand = fakeServer.executeCommandRequests.count { it.command == "slang.getScope" }

        // Collapsing and re-expanding must not re-fetch: AsyncTreeModel keeps the
        // loaded children, so StructureTreeModel is not even asked again
        // (PLAN.md §4 M6 spec 3, M29). This pins user-visible behavior only.
        tree.collapseRow(0)
        PlatformTestUtil.expand(tree, 0)
        PlatformTestUtil.waitWhileBusy(tree)
        assertEquals(afterFirstExpand, fakeServer.executeCommandRequests.count { it.command == "slang.getScope" })
    }

    /** PLAN.md M28: the tree must not send slang.getScope for a lazy instance just to decide whether to draw its expand arrow. */
    fun testUnexpandedLazyInstanceDoesNotPrefetchGetScope() {
        fakeServer.executeCommandResponses = mapOf(
            "slang.getScope" to JsonParser.parseString(
                """[{"kind":"Instance","instName":"top","declName":"top","declKind":"Module","hasChildren":true,"children":[]}]""",
            ),
        )
        openTopFileAndWaitForClient()

        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val tree = panel.currentTree()!!
        PlatformTestUtil.waitWhileBusy(tree)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        fun getScopeParams() = fakeServer.executeCommandRequests
            .filter { it.command == "slang.getScope" }
            .map { TEST_GSON.toJsonTree(it.arguments) }
        assertEquals(
            "top is not expanded yet: only the root slang.getScope(\"\") may have been sent, got ${getScopeParams()}",
            listOf(TEST_GSON.toJsonTree(listOf(""))),
            getScopeParams(),
        )

        PlatformTestUtil.expand(tree, 0)
        PlatformTestUtil.waitWithEventsDispatching(
            "expected a second slang.getScope request after expanding \"top\"",
            { getScopeParams().size >= 2 },
            15,
        )
        assertEquals(TEST_GSON.toJsonTree(listOf("top")), getScopeParams()[1])
        // PLAN.md M29: once the load has finished, one expand sent exactly one getScope("top").
        PlatformTestUtil.waitWhileBusy(tree)
        assertEquals(
            "one expand must send slang.getScope(\"top\") exactly once, got ${getScopeParams()}",
            1,
            getScopeParams().count { it == TEST_GSON.toJsonTree(listOf("top")) },
        )
    }

    /** PLAN.md M28: one representative per row of the leaf-state table; no RPC may be sent while deciding. */
    fun testLeafStateFollowsHasChildrenAndEmbeddedChildren() {
        fakeServer.executeCommandResponses = mapOf("slang.getScope" to JsonParser.parseString("[]"))
        openTopFileAndWaitForClient()
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        val before = fakeServer.executeCommandRequests.size

        val kid = RtlumeHierItem(RtlumeSlangKind.PORT, "p")
        fun check(kind: RtlumeSlangKind, condition: String, item: RtlumeHierItem, expected: LeafState) {
            val actual = RtlumeHierItemTreeNode(project, client, "", item).leafState
            assertEquals("kind=$kind, $condition", expected, actual)
        }
        for (kind in listOf(RtlumeSlangKind.INSTANCE, RtlumeSlangKind.INSTANCE_ARRAY, RtlumeSlangKind.PACKAGE)) {
            check(kind, "hasChildren=true, children empty", RtlumeHierItem(kind, "n", hasChildren = true), LeafState.NEVER)
            check(kind, "hasChildren=true, children embedded", RtlumeHierItem(kind, "n", hasChildren = true, children = listOf(kid)), LeafState.NEVER)
            check(kind, "hasChildren=false", RtlumeHierItem(kind, "n", hasChildren = false), LeafState.ALWAYS)
            check(kind, "hasChildren=false, children non-empty", RtlumeHierItem(kind, "n", hasChildren = false, children = listOf(kid)), LeafState.ALWAYS)
        }
        for (kind in listOf(
            RtlumeSlangKind.SCOPE, RtlumeSlangKind.SCOPE_ARRAY,
            RtlumeSlangKind.INTERFACE_PORT, RtlumeSlangKind.INTERFACE_PORT_ARRAY,
        )) {
            check(kind, "children non-empty", RtlumeHierItem(kind, "n", children = listOf(kid)), LeafState.NEVER)
            check(kind, "children empty", RtlumeHierItem(kind, "n"), LeafState.ALWAYS)
        }
        for (kind in listOf(RtlumeSlangKind.PORT, RtlumeSlangKind.PARAM, RtlumeSlangKind.LOGIC, RtlumeSlangKind.UNKNOWN)) {
            check(kind, "always leaf", RtlumeHierItem(kind, "n"), LeafState.ALWAYS)
        }
        assertEquals("deciding leaf state must not send any RPC", before, fakeServer.executeCommandRequests.size)
    }

    /** PLAN.md M28: for every combination that needs no RPC, "has no children" and "is a leaf" must agree. */
    fun testLeafStateAgreesWithGetChildrenWhenNoRpcNeeded() {
        fakeServer.executeCommandResponses = mapOf("slang.getScope" to JsonParser.parseString("[]"))
        openTopFileAndWaitForClient()
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        val before = fakeServer.executeCommandRequests.size

        val kid = RtlumeHierItem(RtlumeSlangKind.PORT, "p")
        val cases = mutableListOf<Pair<String, RtlumeHierItem>>()
        for (kind in listOf(
            RtlumeSlangKind.SCOPE, RtlumeSlangKind.SCOPE_ARRAY,
            RtlumeSlangKind.INTERFACE_PORT, RtlumeSlangKind.INTERFACE_PORT_ARRAY,
        )) {
            cases += "kind=$kind, children empty" to RtlumeHierItem(kind, "n")
            cases += "kind=$kind, children non-empty" to RtlumeHierItem(kind, "n", children = listOf(kid))
        }
        for (kind in listOf(RtlumeSlangKind.INSTANCE, RtlumeSlangKind.INSTANCE_ARRAY, RtlumeSlangKind.PACKAGE)) {
            cases += "kind=$kind, hasChildren=false, children empty" to RtlumeHierItem(kind, "n", hasChildren = false)
            cases += "kind=$kind, hasChildren=false, children non-empty" to RtlumeHierItem(kind, "n", hasChildren = false, children = listOf(kid))
            cases += "kind=$kind, hasChildren=true, children embedded" to RtlumeHierItem(kind, "n", hasChildren = true, children = listOf(kid))
        }
        for (kind in listOf(RtlumeSlangKind.PORT, RtlumeSlangKind.PARAM, RtlumeSlangKind.LOGIC, RtlumeSlangKind.UNKNOWN)) {
            cases += "kind=$kind, leaf kind" to RtlumeHierItem(kind, "n")
        }
        for ((condition, item) in cases) {
            val node = RtlumeHierItemTreeNode(project, client, "", item)
            assertEquals(
                "$condition: children.isEmpty() must equal (leafState == ALWAYS)",
                node.children.isEmpty(),
                node.leafState == LeafState.ALWAYS,
            )
        }
        assertEquals("no RPC may be needed for these combinations", before, fakeServer.executeCommandRequests.size)
    }

    fun testEnterNavigatesToShowHierLocationWithCorrectParams() {
        fakeServer.executeCommandResponses = mapOf(
            "slang.getScope" to JsonParser.parseString(
                """[{"kind":"Instance","instName":"top","declName":"top","declKind":"Module","hasChildren":false,"children":[]}]""",
            ),
        )
        openTopFileAndWaitForClient()

        val panel = newPanel()
        val tree = selectNodeNamed(panel, "top")

        assertSame("the panel rebuilt its tree behind the test's back", tree, panel.currentTree())
        panel.navigateSelectedNodeForTest(requestFocus = true)

        PlatformTestUtil.waitWithEventsDispatching(
            "fake server never received slang.showHierLocation",
            { fakeServer.executeCommandRequests.any { it.command == "slang.showHierLocation" } },
            15,
        )
        val request = fakeServer.executeCommandRequests.last { it.command == "slang.showHierLocation" }
        val args = TEST_GSON.toJsonTree(request.arguments.single()).asJsonObject
        assertEquals("top", args.get("hierPath").asString)
        assertEquals(true, args.get("takeFocus").asBoolean)
    }

    /**
     * The 150 ms delay in [testSetActiveInstanceSendsHierPath] is the only
     * thing that keeps the CI flake (35475251022) covered, and nothing else
     * asserts that the knob actually delays anything - deleting
     * [RtlumeFakeLspServer.executeCommandDelaysMillis]'s `Thread.sleep`
     * would leave every test green while silently disarming that tripwire.
     * This pins the knob itself, off the LSP path entirely. Two assertions,
     * because a knob that delays *every* command would satisfy the lower
     * bound alone: the delayed command must take at least its delay, and an
     * undelayed one must come back much faster. The upper bound is measured
     * against this run's own `delayed` value rather than a wall-clock
     * constant, so neither assertion depends on how fast the machine is.
     */
    fun testExecuteCommandDelayKnobActuallyDelays() {
        val delayMillis = 150L
        fakeServer.executeCommandDelaysMillis = mapOf("slang.setTopLevel" to delayMillis)

        val undelayed = measureCommandMillis("slang.getScope")
        val delayed = measureCommandMillis("slang.setTopLevel")

        assertTrue(
            "the delay knob did not delay slang.setTopLevel: took ${delayed}ms, expected >= ${delayMillis}ms",
            delayed >= delayMillis,
        )
        assertTrue(
            "a command with no entry in the delay map must not be delayed: " +
                "took ${undelayed}ms, against ${delayed}ms for the delayed one",
            undelayed < delayed / 2,
        )
    }

    /** Wall-clock milliseconds for one direct [RtlumeFakeLspServer.executeCommand] call. */
    private fun measureCommandMillis(command: String): Long {
        val start = System.nanoTime()
        fakeServer.executeCommand(ExecuteCommandParams(command, emptyList())).get()
        return (System.nanoTime() - start) / 1_000_000
    }

    /**
     * publishes [RtlumeHierarchyRefreshListener.TOPIC] after every send
     * (spec 5) - a subscribed [RtlumeHierarchyPanel] must actually re-fetch
     * the hierarchy in response, not just once at construction time.
     */
    fun testApplyRefreshesPanelViaRefreshTopic() {
        fakeServer.executeCommandResponses = mapOf(
            "slang.getScope" to JsonParser.parseString(
                """[{"kind":"Instance","instName":"top","declName":"top","declKind":"Module","hasChildren":false,"children":[]}]""",
            ),
        )
        openTopFileAndWaitForClient()

        val panel = newPanel()
        // Anchor the baseline after the initial fetch has actually landed:
        // constructing the panel only sees the synchronously-started fetch,
        // and a late initial getScope("") would otherwise satisfy the wait
        // below even with no refresh topic at all (PLAN.md §4 M6 第 2 輪冷讀 item 1).
        waitForNodeNamed(panel, "top")
        val getScopeCountAfterInitialBuild = fakeServer.executeCommandRequests.count { it.command == "slang.getScope" }

        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        RtlumeCompilationSourceSync.onApply(project, client)

        PlatformTestUtil.waitWithEventsDispatching(
            "expected the panel to re-fetch slang.getScope after the refresh topic fired",
            { fakeServer.executeCommandRequests.count { it.command == "slang.getScope" } > getScopeCountAfterInitialBuild },
            15,
        )
    }

    fun testSetActiveInstanceSendsHierPath() {
        // Nested (`top.c`), with instName != declName: a root-level node's
        // path has no dot, so sending a truncated/parent path or declName
        // would go unnoticed there (PLAN.md §4 M6 mutation N5).
        fakeServer.executeCommandResponses = mapOf(
            "slang.getScope" to JsonParser.parseString(
                """[{"kind":"Instance","instName":"top","declName":"top_mod","declKind":"Module","hasChildren":true,"children":[
                    {"kind":"Instance","instName":"c","declName":"child","declKind":"Module","hasChildren":false,"children":[]}
                ]}]""",
            ),
            "slang.setActiveInstance" to true,
        )
        // Keeps the CI-only flake (35475251022) covered on every future run:
        // delays the initial slang.setTopLevel round trip enough that
        // RtlumeHierarchyRefreshListener.TOPIC's publish would land after a
        // naively-captured Tree, if openTopFileAndWaitForClient/selectNodeNamed
        // ever regressed back to not tracking the panel's live tree. Only this
        // one test pays the delay - the rest of the class stays fast.
        fakeServer.executeCommandDelaysMillis = mapOf("slang.setTopLevel" to 150L)
        openTopFileAndWaitForClient()

        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        PlatformTestUtil.expand(panel.currentTree()!!, 0)
        val tree = selectNodeNamed(panel, "c")

        assertSame("the panel rebuilt its tree behind the test's back", tree, panel.currentTree())
        panel.setActiveInstanceForSelectedNodeForTest()

        PlatformTestUtil.waitWithEventsDispatching(
            "fake server never received slang.setActiveInstance",
            { fakeServer.executeCommandRequests.any { it.command == "slang.setActiveInstance" } },
            15,
        )
        val request: ExecuteCommandParams = fakeServer.executeCommandRequests.last { it.command == "slang.setActiveInstance" }
        assertEquals(TEST_GSON.toJsonTree(listOf("top.c")), TEST_GSON.toJsonTree(request.arguments))
    }

    /**
     * PLAN.md §4 M6 第 1 輪冷讀 要修 2: `declLoc.uri` is an LSP `DocumentUri`
     * - percent-encoded, so a path with a space comes back as `%20`.
     * `client.descriptor.findFileByUri` (`LspClientDescriptor.kt`) decodes
     * that; the old `VirtualFileManager.findFileByUrl` did not and silently
     * failed to open anything.
     */
    fun testGoToDeclarationOpensFileWithSpaceInPath() {
        val targetFile = myFixture.addFileToProject("has space.sv", "module target; endmodule\n")
        val targetUri = RtlumeLspClientDescriptor(project, "unused").getFileUri(targetFile.virtualFile)
        assertTrue("expected the test fixture's URI to actually be percent-encoded, got: $targetUri", targetUri.contains("%20"))

        fakeServer.executeCommandResponses = mapOf(
            "slang.getScope" to JsonParser.parseString(
                """[{"kind":"Instance","instName":"target","declName":"target","declKind":"Module","hasChildren":false,"children":[],
                    "declLoc":{"uri":"$targetUri","range":{"start":{"line":0,"character":7},"end":{"line":0,"character":13}}}}]""",
            ),
        )
        openTopFileAndWaitForClient()

        val panel = newPanel()
        val tree = selectNodeNamed(panel, "target")

        assertSame("the panel rebuilt its tree behind the test's back", tree, panel.currentTree())
        assertTrue("goToDeclaration should have found and opened the file", panel.goToDeclarationForSelectedNodeForTest())
        assertTrue(
            "expected \"has space.sv\" among the open editors, got: ${FileEditorManager.getInstance(project).openFiles.toList()}",
            FileEditorManager.getInstance(project).openFiles.any { it.path == targetFile.virtualFile.path },
        )
    }

    /**
     * PLAN.md §4 M6 第 1 輪冷讀 要修 1: an `InstanceArray`'s embedded
     * children carry a bracketed `instName` ("[0]") with no array-name
     * prefix (`~/Developer/slang-server` `include/ast/HierarchicalView.h`'s
     * `handleInstanceArray`) - the composed hierPath used to navigate to
     * that element must be "top.arr[0]", not "top.arr.[0]".
     */
    fun testArrayElementHierPathHasNoDotBeforeBracket() {
        fakeServer.executeCommandResponses = mapOf(
            "slang.getScope" to JsonParser.parseString(
                """[{"kind":"InstanceArray","instName":"arr","declName":"child[1:0]","hasChildren":true,"children":[
                    {"kind":"Instance","instName":"[0]","declName":"child","declKind":"Module","hasChildren":false,"children":[]}
                ]}]""",
            ),
            "slang.showHierLocation" to true,
        )
        openTopFileAndWaitForClient()

        val panel = newPanel()
        waitForNodeNamed(panel, "arr")
        PlatformTestUtil.expand(panel.currentTree()!!, 0)
        val tree = selectNodeNamed(panel, "[0]")

        assertSame("the panel rebuilt its tree behind the test's back", tree, panel.currentTree())
        panel.navigateSelectedNodeForTest(requestFocus = true)

        PlatformTestUtil.waitWithEventsDispatching(
            "fake server never received slang.showHierLocation",
            { fakeServer.executeCommandRequests.any { it.command == "slang.showHierLocation" } },
            15,
        )
        val request = fakeServer.executeCommandRequests.last { it.command == "slang.showHierLocation" }
        val args = TEST_GSON.toJsonTree(request.arguments.single()).asJsonObject
        assertEquals("arr[0]", args.get("hierPath").asString)
    }

    // --- refresh rebuilds the tree without leaking and without losing state (PLAN.md M10-2) ---

    /** Every getScope answer has the same shape (fake server responds per command name): top -> top.top -> top.top.top ... */
    private val selfNestingScope = mapOf(
        "slang.getScope" to JsonParser.parseString(
            """[{"kind":"Instance","instName":"top","declName":"top","declKind":"Module","hasChildren":true,"children":[]}]""",
        ),
    )

    private fun hierPathAt(tree: Tree, path: javax.swing.tree.TreePath?): String? =
        (TreeUtil.getAbstractTreeNode(path) as? RtlumeHierItemTreeNode)?.hierPath

    private fun pathOfHierPath(tree: Tree, hierPath: String): javax.swing.tree.TreePath? =
        (0 until tree.rowCount).map { tree.getPathForRow(it) }.firstOrNull { hierPathAt(tree, it) == hierPath }

    private val panels = mutableListOf<RtlumeHierarchyPanel>()

    private fun newPanel(): RtlumeHierarchyPanel =
        RtlumeHierarchyPanel(project).also {
            Disposer.register(testRootDisposable, it)
            panels += it
        }

    private fun getScopeThreads(): List<String> =
        Thread.getAllStackTraces().filter { (_, st) ->
            st.any { it.className == "dev.rtlume.hierarchy.RtlumeHierarchyLspCommands" && it.methodName == "getScope" }
        }.map { it.key.name }

    /**
     * M24-A: a tree still has a `getScope` in flight when a test body ends; `fakeServer.stop()` then
     * closes the socket, the response can't be written, and the worker blocks until TIMEOUT_MILLIS -
     * which the platform's ThreadLeakTracker catches before the panel is disposed. Disposing the panels
     * first cancels it; this probe turns a regression into a named failure instead of a leak report.
     *
     * Limits: the probe only sees a `getScope` that is already in flight when the test body ends. A request
     * issued only while the base class's tearDown pumps events is not seen here; disposing the panels is
     * what stops it (after dispose no task issues a request), the probe cannot observe it.
     */
    private fun assertNoGetScopeBlocked() {
        val deadline = System.nanoTime() + 5_000_000_000L
        var stuck: List<String>
        do {
            stuck = getScopeThreads()
            if (stuck.isEmpty()) return
            Thread.sleep(20)
        } while (System.nanoTime() < deadline)
        check(stuck.isEmpty()) { "getScope still blocked after panels were disposed: $stuck" }
    }

    fun testGetScopeInFlightAtTearDownIsCancelled() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val requestsBefore = fakeServer.executeCommandRequests.count { it.command == "slang.getScope" }
        // The delay must exceed the probe's 5 s window so a single request spans the whole window:
        // the refresh's root getScope("") alone is enough, no other request is needed.
        fakeServer.executeCommandDelaysMillis = mapOf("slang.getScope" to 7_000L)
        panel.refresh()
        PlatformTestUtil.waitWithEventsDispatching(
            "root getScope never reached the server",
            { fakeServer.executeCommandRequests.count { it.command == "slang.getScope" } > requestsBefore },
            15,
        )
        PlatformTestUtil.waitWithEventsDispatching(
            "no thread ever blocked in getScope - the scenario did not form",
            { getScopeThreads().isNotEmpty() },
            15,
        )
        // Deliberately not disposed here: tearDown must cancel it (see assertNoGetScopeBlocked).
    }

    /** M24-A: each command must let a ProcessCanceledException through instead of swallowing it into null. */
    fun testLspCommandsRethrowProcessCanceledException() {
        openTopFileAndWaitForClient()
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        val calls: Map<String, () -> Any?> = mapOf(
            "slang.getScope" to { RtlumeHierarchyLspCommands.getScope(client, "top") },
            "slang.setActiveInstance" to { RtlumeHierarchyLspCommands.setActiveInstance(client, "top") },
            "slang.showHierLocation" to { RtlumeHierarchyLspCommands.showHierLocation(client, "top", false) },
        )
        for ((command, call) in calls) {
            fakeServer.executeCommandDelaysMillis = mapOf(command to 3_000L)
            val before = fakeServer.executeCommandRequests.count { it.command == command }
            val indicator = EmptyProgressIndicator()
            val future = ApplicationManager.getApplication().executeOnPooledThread(Callable {
                try {
                    ProgressManager.getInstance().runProcess(Computable { call() }, indicator)
                    "returned normally"
                } catch (e: ProcessCanceledException) {
                    "PCE"
                }
            })
            PlatformTestUtil.waitWithEventsDispatching(
                "$command never reached the server",
                { fakeServer.executeCommandRequests.count { it.command == command } > before },
                15,
            )
            indicator.cancel()
            assertEquals("$command must rethrow ProcessCanceledException", "PCE", future.get(10, TimeUnit.SECONDS))
        }
        drainSlowRequests()
    }

    fun testRefreshKeepsSelectionAndExpansionOnRebuiltTree() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()

        // Open top and top.top, select top.top.
        waitForNodeNamed(panel, "top")
        val oldTree = panel.currentTree()!!
        PlatformTestUtil.expand(oldTree, 0)
        PlatformTestUtil.waitWithEventsDispatching(
            "top.top never appeared", { pathOfHierPath(oldTree, "top.top") != null }, 15,
        )
        oldTree.selectionPath = pathOfHierPath(oldTree, "top.top")
        assertEquals("top.top", hierPathAt(oldTree, oldTree.selectionPath))

        panel.refresh()

        val newTree = panel.currentTree()!!
        assertNotSame("refresh must build a brand-new Tree", oldTree, newTree)
        PlatformTestUtil.waitWithEventsDispatching(
            "the selection was not restored on the rebuilt tree (selected: ${hierPathAt(newTree, newTree.selectionPath)})",
            { hierPathAt(newTree, newTree.selectionPath) == "top.top" },
            15,
        )
        val top = pathOfHierPath(newTree, "top")
        assertNotNull(top)
        assertTrue("top was expanded before the refresh and must be expanded again", newTree.isExpanded(top))
    }

    fun testRepeatedRefreshDoesNotAccumulateComponentsAndDisposesPreviousTree() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val baseline = panel.cardPanelComponentCountForTest()

        repeat(5) { i ->
            val previousDisposable = panel.currentTreeDisposableForTest()!!
            assertFalse(Disposer.isDisposed(previousDisposable))
            val previousTree = panel.currentTree()

            panel.refresh()

            assertNotSame(previousTree, panel.currentTree())
            assertTrue("refresh #$i did not dispose the previous tree's disposable", Disposer.isDisposed(previousDisposable))
            assertEquals("refresh #$i grew cardPanel", baseline, panel.cardPanelComponentCountForTest())
        }
    }

    fun testSwitchingToEmptyStateDisposesTree() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val baseline = panel.cardPanelComponentCountForTest()
        val disposable = panel.currentTreeDisposableForTest()!!

        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.NONE
        panel.refresh()

        assertEquals(RtlumeHierarchyPanel.CARD_NONE, panel.currentCardForTest())
        assertNull(panel.currentTree())
        assertTrue(Disposer.isDisposed(disposable))
        assertEquals(baseline - 1, panel.cardPanelComponentCountForTest())
    }

    fun testRestoreSkipsNodesTheServerNoLongerReports() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val oldTree = panel.currentTree()!!
        PlatformTestUtil.expand(oldTree, 0)
        PlatformTestUtil.waitWithEventsDispatching(
            "top.top never appeared", { pathOfHierPath(oldTree, "top.top") != null }, 15,
        )
        oldTree.selectionPath = pathOfHierPath(oldTree, "top.top")

        // The server now reports only "pkg": neither top nor top.top exists any more.
        fakeServer.executeCommandResponses = mapOf(
            "slang.getScope" to JsonParser.parseString(
                """[{"kind":"Package","instName":"pkg","declName":"pkg","declKind":"Package"}]""",
            ),
        )
        panel.refresh()

        waitForNodeNamed(panel, "pkg")
        // The restore must have run to completion (and been rejected) before a "no selection" assertion means anything.
        PlatformTestUtil.waitForPromise(panel.restorePromiseForTest()!!, 15_000)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        val newTree = panel.currentTree()!!
        assertNull("a vanished node must not leave a selection behind", newTree.selectionPath)
        assertEquals(RtlumeHierarchyPanel.CARD_TREE, panel.currentCardForTest())
    }

    private fun expandAndWait(tree: Tree, hierPath: String, child: String) {
        PlatformTestUtil.expand(tree, tree.getRowForPath(pathOfHierPath(tree, hierPath)))
        PlatformTestUtil.waitWithEventsDispatching("$child never appeared", { pathOfHierPath(tree, child) != null }, 15)
    }

    /** F3: expanded nodes that are not ancestors of the selection - only the expansion loop can bring these back. */
    fun testRefreshRestoresExpansionOfNodesThatAreNotSelectionAncestors() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val oldTree = panel.currentTree()!!
        PlatformTestUtil.expand(oldTree, 0)
        PlatformTestUtil.waitWithEventsDispatching("top.top never appeared", { pathOfHierPath(oldTree, "top.top") != null }, 15)
        expandAndWait(oldTree, "top.top", "top.top.top")
        oldTree.selectionPath = pathOfHierPath(oldTree, "top")

        panel.refresh()
        PlatformTestUtil.waitForPromise(panel.restorePromiseForTest()!!, 15_000)

        val newTree = panel.currentTree()!!
        assertEquals("top", hierPathAt(newTree, newTree.selectionPath))
        assertTrue("top.top was expanded before the refresh", newTree.isExpanded(pathOfHierPath(newTree, "top.top")))
        assertTrue("top was expanded before the refresh", newTree.isExpanded(pathOfHierPath(newTree, "top")))
    }

    /** F2: a second refresh before the first restore finished must not lose the original state. */
    fun testRefreshBeforeRestoreFinishedKeepsOriginalState() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val oldTree = panel.currentTree()!!
        PlatformTestUtil.expand(oldTree, 0)
        PlatformTestUtil.waitWithEventsDispatching("top.top never appeared", { pathOfHierPath(oldTree, "top.top") != null }, 15)
        // top.top itself expanded: restoring the selection only expands its ancestors, so only the pending expansion can bring this back.
        expandAndWait(oldTree, "top.top", "top.top.top")
        oldTree.selectionPath = pathOfHierPath(oldTree, "top.top")

        // Same EDT tick: the first restore cannot have made any progress when the second refresh collects state.
        panel.refresh()
        panel.refresh()
        PlatformTestUtil.waitForPromise(panel.restorePromiseForTest()!!, 15_000)

        val newTree = panel.currentTree()!!
        assertEquals("top.top", hierPathAt(newTree, newTree.selectionPath))
        assertTrue(newTree.isExpanded(pathOfHierPath(newTree, "top")))
        assertTrue("top.top was expanded before the first refresh", newTree.isExpanded(pathOfHierPath(newTree, "top.top")))
    }

    /** F9: a selection the user makes while the restore is still walking down must not be overwritten. */
    fun testLateRestoreDoesNotOverrideUsersNewSelection() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val oldTree = panel.currentTree()!!
        PlatformTestUtil.expand(oldTree, 0)
        PlatformTestUtil.waitWithEventsDispatching("top.top never appeared", { pathOfHierPath(oldTree, "top.top") != null }, 15)
        oldTree.selectionPath = pathOfHierPath(oldTree, "top.top")

        // Slow every getScope from here on: the restore needs a further round trip (top's children) after "top" shows up.
        fakeServer.executeCommandDelaysMillis = mapOf("slang.getScope" to 1500L)
        panel.refresh()
        val newTree = panel.currentTree()!!
        PlatformTestUtil.waitWithEventsDispatching("top never appeared on the rebuilt tree", { pathOfHierPath(newTree, "top") != null }, 15)
        assertTrue("the restore finished before the user could act - delay too short", panel.restorePromiseForTest()!!.state == Promise.State.PENDING)
        newTree.selectionPath = pathOfHierPath(newTree, "top")

        PlatformTestUtil.waitForPromise(panel.restorePromiseForTest()!!, 30_000)
        assertEquals("top", hierPathAt(newTree, newTree.selectionPath))
    }

    /** F4: the models hang off the per-tree disposable, so replacing the tree disposes them (not just the wrapper). */
    fun testRefreshDisposesPreviousTreeModels() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val asyncModel = panel.currentTree()!!.model as com.intellij.ui.tree.AsyncTreeModel
        val structureModel = asyncModel.model as Disposable
        assertFalse(Disposer.isDisposed(asyncModel))
        assertFalse(Disposer.isDisposed(structureModel))

        panel.refresh()

        assertTrue("AsyncTreeModel of the replaced tree leaked", Disposer.isDisposed(asyncModel))
        assertTrue("StructureTreeModel of the replaced tree leaked", Disposer.isDisposed(structureModel))
    }

    /** F6: the no-client branch drops the tree too. */
    fun testSwitchingToNoClientStateDisposesTree() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val disposable = panel.currentTreeDisposableForTest()!!
        val baseline = panel.cardPanelComponentCountForTest()

        LspClientManager.getInstance(project).stopClients(RtlumeLspIntegrationProvider::class.java)
        PlatformTestUtil.waitWithEventsDispatching(
            "client never stopped",
            { LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).isEmpty() },
            15,
        )
        panel.refresh()

        assertEquals(RtlumeHierarchyPanel.CARD_NO_CLIENT, panel.currentCardForTest())
        assertNull(panel.currentTree())
        assertTrue(Disposer.isDisposed(disposable))
        assertEquals(baseline - 1, panel.cardPanelComponentCountForTest())
    }

    /** F7: disposing the panel disposes the tree's disposable (it is parented to the panel). */
    fun testDisposingPanelDisposesTree() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val disposable = panel.currentTreeDisposableForTest()!!
        assertFalse(Disposer.isDisposed(disposable))

        Disposer.dispose(panel)

        assertTrue(Disposer.isDisposed(disposable))
        // A refresh queued before the dispose must not build a new tree under the disposed panel.
        panel.refresh()
        assertSame(disposable, panel.currentTreeDisposableForTest())
    }

    /** Every getScope answer has two siblings, "a" and "b": a -> a.a, a.b; b -> b.a, b.b ... */
    private val siblingScope = mapOf(
        "slang.getScope" to JsonParser.parseString(
            """[{"kind":"Instance","instName":"a","declName":"m","declKind":"Module","hasChildren":true,"children":[]},
                {"kind":"Instance","instName":"b","declName":"m","declKind":"Module","hasChildren":true,"children":[]}]""",
        ),
    )

    /** R3a: two expanded sibling branches (neither an ancestor of the other, nor of the selection) must both come back. */
    fun testRefreshRestoresExpansionOfBothSiblingBranches() {
        fakeServer.executeCommandResponses = siblingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        PlatformTestUtil.waitWithEventsDispatching("a never appeared", { panel.currentTree()?.let { pathOfHierPath(it, "b") } != null }, 15)
        val oldTree = panel.currentTree()!!
        expandAndWait(oldTree, "a", "a.a")
        expandAndWait(oldTree, "b", "b.a")
        // "b" itself: the selection restore expands only ancestors, so neither sibling is brought back by it.
        oldTree.selectionPath = pathOfHierPath(oldTree, "b")

        panel.refresh()
        PlatformTestUtil.waitForPromise(panel.restorePromiseForTest()!!, 15_000)

        val newTree = panel.currentTree()!!
        assertTrue("a was expanded before the refresh", newTree.isExpanded(pathOfHierPath(newTree, "a")))
        assertTrue("b was expanded before the refresh", newTree.isExpanded(pathOfHierPath(newTree, "b")))
    }

    /** R3b: state still waiting to be restored must not leak into a tree built after the empty state. */
    fun testPendingRestoreStateIsDroppedWhenSwitchingToEmptyState() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val oldTree = panel.currentTree()!!
        PlatformTestUtil.expand(oldTree, 0)
        PlatformTestUtil.waitWithEventsDispatching("top.top never appeared", { pathOfHierPath(oldTree, "top.top") != null }, 15)
        oldTree.selectionPath = pathOfHierPath(oldTree, "top.top")

        fakeServer.executeCommandDelaysMillis = mapOf("slang.getScope" to 1500L)
        panel.refresh()
        val slowTree = panel.currentTree()!!
        PlatformTestUtil.waitWithEventsDispatching("top never appeared on the rebuilt tree", { pathOfHierPath(slowTree, "top") != null }, 15)
        assertTrue("the restore finished too early - delay too short", panel.restorePromiseForTest()!!.state == Promise.State.PENDING)

        val settings = RtlumeProjectSettings.getInstance(project)
        val originalSource = settings.compilationSource
        settings.compilationSource = RtlumeCompilationSource.NONE
        panel.refresh()
        assertNull(panel.currentTree())
        assertNull("the empty state has nothing to wait for", panel.restorePromiseForTest())

        fakeServer.executeCommandDelaysMillis = emptyMap()
        settings.compilationSource = originalSource
        panel.refresh()
        waitForNodeNamed(panel, "top")
        PlatformTestUtil.waitForPromise(panel.restorePromiseForTest()!!, 15_000)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        val newTree = panel.currentTree()!!
        assertNull("the new tree must not inherit the old selection", newTree.selectionPath)
        assertFalse("the new tree must not inherit the old expansion", newTree.isExpanded(pathOfHierPath(newTree, "top")))
    }

    /** R3c: a selection the user made on the new tree while the restore was pending wins over the pending one at the next refresh. */
    fun testUsersSelectionWhilePendingWinsAtNextRefresh() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val oldTree = panel.currentTree()!!
        PlatformTestUtil.expand(oldTree, 0)
        PlatformTestUtil.waitWithEventsDispatching("top.top never appeared", { pathOfHierPath(oldTree, "top.top") != null }, 15)
        oldTree.selectionPath = pathOfHierPath(oldTree, "top.top")

        fakeServer.executeCommandDelaysMillis = mapOf("slang.getScope" to 1500L)
        panel.refresh()
        val slowTree = panel.currentTree()!!
        PlatformTestUtil.waitWithEventsDispatching("top never appeared on the rebuilt tree", { pathOfHierPath(slowTree, "top") != null }, 15)
        assertTrue("the restore finished too early - delay too short", panel.restorePromiseForTest()!!.state == Promise.State.PENDING)
        slowTree.selectionPath = pathOfHierPath(slowTree, "top")

        panel.refresh()
        PlatformTestUtil.waitForPromise(panel.restorePromiseForTest()!!, 30_000)

        val newTree = panel.currentTree()!!
        assertEquals("top", hierPathAt(newTree, newTree.selectionPath))
    }

    /** R3d: a first build has nothing to restore, and its promise must still settle. */
    fun testRestorePromiseSettlesOnFirstBuild() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        PlatformTestUtil.waitForPromise(panel.restorePromiseForTest()!!, 15_000)
    }

    // --- external reveal entry point (PLAN.md M17 A1) ---

    private fun awaitReveal(panel: RtlumeHierarchyPanel, hierPath: String): Boolean? {
        val promise = panel.selectHierPath(hierPath)
        PlatformTestUtil.waitWithEventsDispatching("selectHierPath($hierPath) never settled", { (promise.state != Promise.State.PENDING) }, 15)
        return promise.blockingGet(1000)
    }

    fun testSelectHierPathOverridesExistingSelection() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val tree = panel.currentTree()!!
        PlatformTestUtil.expand(tree, 0)
        PlatformTestUtil.waitWithEventsDispatching("top.top never appeared", { pathOfHierPath(tree, "top.top") != null }, 15)
        tree.selectionPath = pathOfHierPath(tree, "top.top")

        assertEquals(true, awaitReveal(panel, "top"))
        assertEquals("top", hierPathAt(tree, tree.selectionPath))
    }

    fun testSelectHierPathExpandsCollapsedAncestors() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val tree = panel.currentTree()!!
        assertFalse(tree.isExpanded(pathOfHierPath(tree, "top")))

        assertEquals(true, awaitReveal(panel, "top.top.top"))
        assertEquals("top.top.top", hierPathAt(tree, tree.selectionPath))
        assertTrue(tree.isExpanded(pathOfHierPath(tree, "top")))
        assertTrue(tree.isExpanded(pathOfHierPath(tree, "top.top")))
    }

    fun testSelectHierPathHandlesBracketedPath() {
        fakeServer.executeCommandResponses = mapOf(
            "slang.getScope" to JsonParser.parseString(
                """[{"kind":"InstanceArray","instName":"arr","declName":"child[1:0]","hasChildren":true,"children":[
                    {"kind":"Instance","instName":"[0]","declName":"child","declKind":"Module","hasChildren":false,"children":[]},
                    {"kind":"Instance","instName":"[1]","declName":"child","declKind":"Module","hasChildren":false,"children":[]}
                ]}]""",
            ),
        )
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "arr")

        assertEquals(true, awaitReveal(panel, "arr[1]"))
        val tree = panel.currentTree()!!
        assertEquals("arr[1]", hierPathAt(tree, tree.selectionPath))
    }

    fun testSelectHierPathReturnsFalseForMissingPathAndKeepsSelection() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val tree = selectNodeNamed(panel, "top")

        assertEquals(false, awaitReveal(panel, "top.nope"))
        assertEquals(false, awaitReveal(panel, "nothere"))
        assertEquals("top", hierPathAt(tree, tree.selectionPath))
    }

    fun testSelectHierPathOnNonTreeCardReturnsNull() {
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.NONE
        val panel = newPanel()
        assertEquals(RtlumeHierarchyPanel.CARD_NONE, panel.currentCardForTest())

        assertNull(panel.selectHierPath("top.u1").blockingGet(1000))
    }

    fun testSelectHierPathSurvivesRefreshWhileInFlight() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")

        val promise = panel.selectHierPath("top.top")
        panel.refresh()
        val newTree = panel.currentTree()!!
        PlatformTestUtil.waitWithEventsDispatching("request was lost across refresh", { (promise.state != Promise.State.PENDING) }, 15)
        assertEquals(true, promise.blockingGet(1000))
        assertEquals("top.top", hierPathAt(newTree, newTree.selectionPath))
    }

    fun testSelectHierPathPendingRequestSettlesNullWhenSwitchingToEmptyState() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")

        val promise = panel.selectHierPath("top.top.top")
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.NONE
        panel.refresh()
        assertTrue((promise.state != Promise.State.PENDING))
        assertNull(promise.blockingGet(1000))
    }

    /** The real tool window path is not driven here: the test ToolWindowManager is headless and never runs the factory. This only pins that it does not throw. */
    fun testRevealWithoutToolWindowDoesNotThrow() {
        RtlumeHierarchyReveal.reveal(project, "top.u1")
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
    }

    // --- A1 round 1 cold-read follow-ups ---

    private fun settled(promise: Promise<*>) = promise.state != Promise.State.PENDING

    private fun awaitSettled(what: String, promise: Promise<*>) =
        PlatformTestUtil.waitWithEventsDispatching("$what never settled", { settled(promise) }, 15)

    /** Lets a slowed getScope that outlives the test body finish, so no pooled thread is still blocked in sendRequestSync at tearDown (thread-leak check). */
    private fun drainSlowRequests() {
        fakeServer.executeCommandDelaysMillis = emptyMap()
        PlatformTestUtil.waitWithEventsDispatching(
            "slowed requests never finished",
            { fakeServer.executeCommandCompleted.get() >= fakeServer.executeCommandRequests.size },
            15,
        )
    }

    private fun captureNotifications(): MutableList<Notification> {
        val notifications = CopyOnWriteArrayList<Notification>()
        project.messageBus.connect(testRootDisposable).subscribe(
            Notifications.TOPIC,
            object : Notifications {
                override fun notify(notification: Notification) {
                    if (notification.groupId == RtlumeLspNotifications.GROUP_ID) notifications.add(notification)
                }
            },
        )
        return notifications
    }

    /** F3: the id the reveal looks up is the id plugin.xml registers. */
    fun testToolWindowIdMatchesPluginXml() {
        assertTrue(ToolWindowEP.EP_NAME.extensionList.any { it.id == RtlumeHierarchyToolWindowFactory.TOOL_WINDOW_ID })
    }

    /** F1: a tree that was built without the path raises exactly one "not found" notification. */
    fun testSelectAndReportNotifiesWhenInstanceMissing() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val notifications = captureNotifications()

        RtlumeHierarchyReveal.selectAndReport(project, panel, "top.nope")
        PlatformTestUtil.waitWithEventsDispatching("no notification raised", { notifications.isNotEmpty() }, 15)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        assertEquals(1, notifications.size)
        assertTrue(notifications.single().content, notifications.single().content.contains("Could not find instance top.nope in the hierarchy"))
    }

    /** F1: a found instance raises nothing. */
    fun testSelectAndReportIsSilentWhenFound() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        val notifications = captureNotifications()

        RtlumeHierarchyReveal.selectAndReport(project, panel, "top")
        PlatformTestUtil.waitWithEventsDispatching("top never selected", { hierPathAt(panel.currentTree()!!, panel.currentTree()!!.selectionPath) == "top" }, 15)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        assertEquals(emptyList<Notification>(), notifications)
    }

    /** F1: a non-tree card explains itself; the reveal adds no notification. */
    fun testSelectAndReportIsSilentOnNonTreeCard() {
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.NONE
        val panel = newPanel()
        val notifications = captureNotifications()

        RtlumeHierarchyReveal.selectAndReport(project, panel, "top.u1")
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        assertEquals(emptyList<Notification>(), notifications)
    }

    /** F2: the first call is still walking (getScope is slow) when the second arrives. */
    fun testSelectHierPathSecondCallSupersedesPendingFirst() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        val tree = selectNodeNamed(panel, "top")
        tree.clearSelection()

        fakeServer.executeCommandDelaysMillis = mapOf("slang.getScope" to 1500L)
        try {
            val first = panel.selectHierPath("top.top")
            assertFalse("the first request must still be walking", settled(first))
            val second = panel.selectHierPath("top")

            assertTrue("the superseded request settles at once", settled(first))
            assertNull(first.blockingGet(1000))
            awaitSettled("second", second)
            assertEquals(true, second.blockingGet(1000))
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals("top", hierPathAt(tree, tree.selectionPath))
        } finally {
            drainSlowRequests()
        }
    }

    /** F2: disposing the panel settles the in-flight request with null, and later calls answer null. */
    fun testSelectHierPathSettlesNullOnDisposeAndAfter() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")

        fakeServer.executeCommandDelaysMillis = mapOf("slang.getScope" to 1500L)
        try {
            val pending = panel.selectHierPath("top.top")
            assertFalse("the request must still be walking", settled(pending))
            Disposer.dispose(panel)

            assertTrue(settled(pending))
            assertNull(pending.blockingGet(1000))
            val after = panel.selectHierPath("top")
            assertTrue(settled(after))
            assertNull(after.blockingGet(1000))
        } finally {
            drainSlowRequests()
        }
    }

    /** F2: the NO_CLIENT branch of refresh settles the pending request (the existing test only covers NONE). */
    fun testSelectHierPathPendingRequestSettlesNullWhenSwitchingToNoClient() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        LspClientManager.getInstance(project).stopClients(RtlumeLspIntegrationProvider::class.java)
        PlatformTestUtil.waitWithEventsDispatching(
            "client never stopped",
            { LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).isEmpty() },
            15,
        )

        // No events are dispatched between the call and refresh(), so the walk cannot have settled it yet.
        val promise = panel.selectHierPath("top")
        assertFalse(settled(promise))
        panel.refresh()

        assertEquals(RtlumeHierarchyPanel.CARD_NO_CLIENT, panel.currentCardForTest())
        assertTrue(settled(promise))
        assertNull(promise.blockingGet(1000))
    }

    /** F4: a listener that re-enters selectHierPath while its request is being superseded keeps its own request. */
    fun testSelectHierPathReentrantCallFromSupersededListenerSettles() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")

        fakeServer.executeCommandDelaysMillis = mapOf("slang.getScope" to 1500L)
        try {
            var reentrant: Promise<Boolean?>? = null
            val first = panel.selectHierPath("top.top")
            first.onSuccess { reentrant = panel.selectHierPath("top") }
            val second = panel.selectHierPath("top.top.top")

            assertNull(first.blockingGet(1000))
            assertTrue("second was replaced by the re-entrant call", settled(second))
            awaitSettled("re-entrant request", reentrant!!)
            assertEquals(true, reentrant!!.blockingGet(1000))
        } finally {
            drainSlowRequests()
        }
    }

    /** F4: same, for a listener on a request that settles normally. */
    fun testSelectHierPathReentrantCallFromSuccessListenerSettles() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")

        var reentrant: Promise<Boolean?>? = null
        panel.selectHierPath("top").onSuccess { reentrant = panel.selectHierPath("top.top") }

        PlatformTestUtil.waitWithEventsDispatching("listener never ran", { reentrant != null }, 15)
        awaitSettled("re-entrant request", reentrant!!)
        assertEquals(true, reentrant!!.blockingGet(1000))
        val tree = panel.currentTree()!!
        assertEquals("top.top", hierPathAt(tree, tree.selectionPath))
    }

    /** F6: the root load failed, the tree holds only the error node and says so itself: null, and no "not found" notification. */
    fun testSelectHierPathOnLoadErrorTreeReturnsNullWithoutNotification() {
        fakeServer.executeCommandResponses = mapOf("slang.getScope" to null)
        openTopFileAndWaitForClient()
        val panel = newPanel()
        PlatformTestUtil.waitWithEventsDispatching(
            "error node never appeared",
            { panel.currentTree()?.let { t -> t.rowCount > 0 && TreeUtil.getAbstractTreeNode(t.getPathForRow(0)) is RtlumeHierarchyErrorNode } == true },
            15,
        )
        val notifications = captureNotifications()

        assertNull(awaitReveal(panel, "top"))
        val reported = RtlumeHierarchyReveal.selectAndReport(project, panel, "top")
        awaitSettled("selectAndReport", reported)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(emptyList<Notification>(), notifications)
    }

    /** Collects every selection change, so a test can see a path that was selected only briefly. */
    private class RecordingSelectionModel : DefaultTreeSelectionModel() {
        val seen = mutableListOf<TreePath?>()
        override fun setSelectionPaths(paths: Array<TreePath>?) {
            super.setSelectionPaths(paths)
            seen.addAll(paths.orEmpty())
        }
    }

    /** A selection model that refuses every selection, like a tree that cannot show the node. */
    private class VetoingSelectionModel : DefaultTreeSelectionModel() {
        override fun setSelectionPaths(paths: Array<TreePath>?) {}
        override fun addSelectionPaths(paths: Array<TreePath>?) {}
    }

    /**
     * A2 round 2 (runReveal's `pendingReveal?.second !== result` guards): the two calls are made without
     * pumping EDT events in between, so the superseded walk's onSuccess reaches the EDT after the newer
     * request took over the field. It must not select its own path (nor settle the newer request early).
     */
    fun testSelectHierPathSupersededWalkDoesNotSelectItsPath() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        val tree = selectNodeNamed(panel, "top")
        tree.clearSelection()
        val model = RecordingSelectionModel()
        tree.selectionModel = model

        val first = panel.selectHierPath("top.top")
        val second = panel.selectHierPath("top.top.top")
        awaitSettled("second", second)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        assertNull(first.blockingGet(1000))
        assertEquals(true, second.blockingGet(1000))
        assertEquals("top.top.top", hierPathAt(tree, tree.selectionPath))
        assertEquals(listOf("top.top.top"), model.seen.map { hierPathAt(tree, it) })
    }

    /**
     * runReveal's onError guard: a superseded walk that fails ("nothere") must neither settle the newer request nor notify.
     * The newer request goes through [RtlumeHierarchyReveal.selectAndReport] (the only notifier; the panel itself is silent),
     * so the "no notification" assertion is wired to the real notifier (it is checked first, so a regression names it).
     * The failing walk is decided on the already-loaded root level, while "top.top" still needs a getScope("top") round
     * trip, so walk 1's onError reaches the EDT before walk 2 finishes.
     */
    fun testSelectHierPathSupersededFailingWalkDoesNotSettleNewerRequest() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        val tree = selectNodeNamed(panel, "top")
        tree.clearSelection()
        val notifications = captureNotifications()

        val first = panel.selectHierPath("nothere")
        val second = RtlumeHierarchyReveal.selectAndReport(project, panel, "top.top")
        awaitSettled("second", second)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        assertEquals(emptyList<Notification>(), notifications)
        assertNull(first.blockingGet(1000))
        assertEquals(true, second.blockingGet(1000))
        assertEquals("top.top", hierPathAt(tree, tree.selectionPath))
    }

    /**
     * runReveal's second guard (after selectPath): a selection listener refreshes the panel while the walk's
     * selectPath runs on the OLD tree. The old tree still reports the path as selected, so without the `tree !== t`
     * check the outer request would settle true right there, before the replayed walk selected anything on the new tree.
     * The settle-time snapshot is what tells the two apart.
     */
    fun testSelectHierPathRefreshFromSelectionListenerSettlesOnlyAfterNewTreeSelection() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        val tree = selectNodeNamed(panel, "top")
        tree.clearSelection()

        var refreshed = false
        tree.addTreeSelectionListener {
            if (!refreshed) {
                refreshed = true
                panel.refresh()
            }
        }
        val outer = panel.selectHierPath("top.top")
        var selectedWhenSettled: String? = "<not settled>"
        outer.onSuccess {
            val current = panel.currentTree()
            selectedWhenSettled = current?.let { hierPathAt(it, it.selectionPath) }
        }
        awaitSettled("outer", outer)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        assertTrue(refreshed)
        assertEquals(true, outer.blockingGet(1000))
        assertEquals("top.top", selectedWhenSettled)
        val newTree = panel.currentTree()!!
        assertNotSame(tree, newTree)
        assertEquals("top.top", hierPathAt(newTree, newTree.selectionPath))
    }

    /** A selection listener re-enters selectHierPath while the outer walk's selectPath runs: the outer must not settle the re-entrant request. */
    fun testSelectHierPathReentrantFromSelectionListenerKeepsItsOwnRequest() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        val tree = selectNodeNamed(panel, "top")
        tree.clearSelection()

        // The re-entrant target must differ from the outer path. The discriminator is the final selection assertion:
        // with the post-selectPath guard removed, the outer would settle the re-entrant promise with the same true,
        // so the promise assertions alone cannot tell the difference.
        var reentrant: Promise<Boolean?>? = null
        tree.addTreeSelectionListener {
            if (reentrant == null) reentrant = panel.selectHierPath("top")
        }
        val outer = panel.selectHierPath("top.top")
        awaitSettled("outer", outer)
        assertNull(outer.blockingGet(1000))
        // The outer invokeLater has finished here; the re-entrant request must not have been settled by it.
        awaitSettled("re-entrant request", reentrant!!)
        assertEquals(true, reentrant!!.blockingGet(1000))
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals("top", hierPathAt(tree, tree.selectionPath))
    }

    /** F5: the tree refuses the selection, so the promise is null (not true) and selectAndReport stays silent. */
    fun testSelectHierPathReturnsNullWhenTreeRefusesSelection() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        panel.currentTree()!!.selectionModel = VetoingSelectionModel()
        val notifications = captureNotifications()

        assertNull(awaitReveal(panel, "top"))
        val reported = RtlumeHierarchyReveal.selectAndReport(project, panel, "top")
        awaitSettled("selectAndReport", reported)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertNull(reported.blockingGet(1000))
        assertTrue(panel.currentTree()!!.isSelectionEmpty)
        assertEquals(emptyList<Notification>(), notifications)
    }

    /** F7: selectHierPath touches Swing state, so a call off the EDT must throw. */
    fun testSelectHierPathOffEdtThrows() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")

        val future = ApplicationManager.getApplication().executeOnPooledThread(Callable { panel.selectHierPath("top") })
        try {
            future.get(15, TimeUnit.SECONDS)
            fail("selectHierPath must refuse a non-EDT caller")
        } catch (expected: ExecutionException) {
            // thrown by ThreadingAssertions.assertEventDispatchThread
            val messages = generateSequence<Throwable>(expected) { it.cause }.mapNotNull { it.message }.toList()
            assertTrue("cause chain must carry the EDT assertion: $messages", messages.any { it.contains("EDT") })
        }
    }

    // --- slang/activeInstanceChanged follows (PLAN.md M17 C2, D4) ---

    private fun pushActiveInstance(hierPath: Any?, source: String = "codeLensSelect") {
        val params = JsonObject()
        if (hierPath is String) params.addProperty("hierPath", hierPath)
        if (hierPath is Number) params.addProperty("hierPath", hierPath)
        params.addProperty("interactionSource", source)
        fakeServer.notifyClient("slang/activeInstanceChanged", params)
    }

    /** Everything the client has been sent so far is handled and its EDT work queued; then drain the EDT. */
    private fun awaitPushHandled() {
        fakeServer.awaitClientProcessed()
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
    }

    private fun awaitNoPendingReveal(panel: RtlumeHierarchyPanel) =
        PlatformTestUtil.waitWithEventsDispatching(
            { "the reveal never settled" },
            { !panel.hasPendingRevealForTest() },
            15,
        )

    private fun selectedHierPath(panel: RtlumeHierarchyPanel): String? =
        panel.currentTree()?.let { hierPathAt(it, it.selectionPath) }

    private fun awaitSelected(panel: RtlumeHierarchyPanel, hierPath: String) =
        PlatformTestUtil.waitWithEventsDispatching(
            { "selection never became $hierPath; is ${selectedHierPath(panel)}" },
            { selectedHierPath(panel) == hierPath },
            15,
        )

    /** Records every selection the panel's current tree ends up with, so "unchanged" also covers a select-then-revert. */
    private fun recordSelections(panel: RtlumeHierarchyPanel): MutableList<String?> {
        val seen = mutableListOf<String?>()
        val tree = panel.currentTree()!!
        tree.addTreeSelectionListener { seen.add(hierPathAt(tree, tree.selectionPath)) }
        return seen
    }

    /** a: the notification replaces the existing selection, for a nested path (ancestors get expanded). */
    fun testActiveInstanceChangedSelectsNestedPathOverExistingSelection() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        assertEquals(true, awaitReveal(panel, "top"))

        pushActiveInstance("top.top.top", source = "hierarchy")
        // Checks the barrier the other tests rely on: once it returns, the request exists (walking) or is already done.
        awaitPushHandled()
        assertTrue(
            "awaitPushHandled returned before the notification reached the panel",
            panel.hasPendingRevealForTest() || selectedHierPath(panel) == "top.top.top",
        )
        awaitSelected(panel, "top.top.top")
    }

    /** b: a path the tree lacks changes nothing and raises no notification; a sentinel pushed after it proves the first was handled. */
    fun testActiveInstanceChangedForMissingPathKeepsSelectionAndIsSilent() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        assertEquals(true, awaitReveal(panel, "top"))
        val notifications = captureNotifications()
        val seen = recordSelections(panel)

        pushActiveInstance("top.nope")
        // The request must really run to its "not found" end before anything else is pushed: it is superseded otherwise.
        awaitPushHandled()
        awaitNoPendingReveal(panel)
        awaitPushHandled()
        assertEquals("the missing path must not touch the selection", emptyList<String?>(), seen)
        assertEquals(emptyList<Notification>(), notifications)

        pushActiveInstance("top.top") // the client still follows afterwards
        awaitSelected(panel, "top.top")
    }

    /**
     * c: params that are null, not an object, or lack a string hierPath are dropped without an exception. lsp4j swallows a
     * notification method's exception into a JUL warning, so that log is what proves the guard is there.
     */
    fun testActiveInstanceChangedWithMalformedParamsIsIgnored() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        assertEquals(true, awaitReveal(panel, "top"))
        val seen = recordSelections(panel)
        val warnings = CopyOnWriteArrayList<String>()
        val julHandler = object : Handler() {
            override fun publish(record: LogRecord) {
                if (record.level.intValue() >= Level.WARNING.intValue()) warnings.add("${record.level}: ${record.message} ${record.thrown}")
            }

            override fun flush() = Unit

            override fun close() = Unit
        }
        val remoteEndpointLog = Logger.getLogger(RemoteEndpoint::class.java.name)
        remoteEndpointLog.addHandler(julHandler)
        try {
            pushActiveInstance(null)
            pushActiveInstance(42)
            // Gson drops null members, so on the wire this is the same `{}` as a missing hierPath.
            fakeServer.notifyClient("slang/activeInstanceChanged", JsonObject().also { it.add("hierPath", JsonNull.INSTANCE) })
            fakeServer.notifyClient("slang/activeInstanceChanged", JsonObject().also { it.add("hierPath", JsonArray()) })
            fakeServer.notifyClient("slang/activeInstanceChanged", null)
            // Non-object params. Not an empty array: lsp4j unwraps an array whose only element is the single parameter, so
            // `[]` (like `["a","b"]`) fails to parse and never reaches the method.
            fakeServer.notifyClient("slang/activeInstanceChanged", JsonPrimitive(42))
            fakeServer.notifyClient("slang/activeInstanceChanged", JsonPrimitive("top.top"))
            awaitPushHandled()
        } finally {
            remoteEndpointLog.removeHandler(julHandler)
        }
        assertEquals("lsp4j must not have caught an exception from the handler", emptyList<String>(), warnings.toList())
        // A guard that turned junk into some path would leave a request walking; the earlier reveal of top has settled.
        assertFalse("malformed params must not start a reveal", panel.hasPendingRevealForTest())
        // ... and one that already settled would have selected its path, unless that is the current selection `top`
        // (selecting and settling share one EDT runnable).
        assertEquals("malformed params must not move the selection", emptyList<String?>(), seen.toList())

        pushActiveInstance("top.top")
        awaitSelected(panel, "top.top")
        assertEquals(listOf<String?>("top.top"), seen)
    }

    /** d: after dispose nothing is registered and a push is harmless; a replacement panel is followed and the old one's dispose cannot unregister it. */
    fun testActiveInstanceChangedAfterPanelDisposeAndReplacement() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        val old = newPanel()
        waitForNodeNamed(old, "top")
        assertSame(old, RtlumeHierarchyPanel.registeredPanelForTest(project))

        val replacement = newPanel()
        waitForNodeNamed(replacement, "top")
        assertSame(replacement, RtlumeHierarchyPanel.registeredPanelForTest(project))
        Disposer.dispose(old)
        assertSame("disposing the old panel must not unregister the new one", replacement, RtlumeHierarchyPanel.registeredPanelForTest(project))
        pushActiveInstance("top.top")
        awaitSelected(replacement, "top.top")

        Disposer.dispose(replacement)
        assertNull(RtlumeHierarchyPanel.registeredPanelForTest(project))
        pushActiveInstance("top")
        awaitPushHandled()
        assertNull("a push after dispose must not register or build anything", RtlumeHierarchyPanel.registeredPanelForTest(project))

        val fresh = newPanel()
        waitForNodeNamed(fresh, "top")
        pushActiveInstance("top.top", source = "codeLensGotoInstantiation")
        awaitSelected(fresh, "top.top")
    }

    /** Set by [diagramPanel]; [tearDown] puts the trust flag and the per-project running flag back. */
    private var trustedBefore: Boolean? = null

    override fun tearDown() {
        var failure: Throwable? = null
        try {
            try {
                trustedBefore?.let { TrustedProjects.setProjectTrusted(project, it) }
                RtlumeSchematicState.getInstance(project).running.set(false)
            } finally {
                try {
                    panels.filterNot { Disposer.isDisposed(it) }.forEach { Disposer.dispose(it) }
                } finally {
                    panels.clear()
                }
            }
            assertNoGetScopeBlocked()
        } catch (t: Throwable) {
            failure = t
        } finally {
            try {
                super.tearDown()
            } catch (t: Throwable) {
                failure?.addSuppressed(t) ?: run { failure = t }
            }
        }
        failure?.let { throw it }
    }

    private val diagramScope = mapOf(
        "slang.getScope" to JsonParser.parseString(
            """[
                {"kind":"Instance","instName":"u_top","declName":"top_mod","declKind":"Module","hasChildren":false,"children":[]},
                {"kind":"Instance","instName":"u_ifc","declName":"ifc_decl","declKind":"Interface","hasChildren":false,"children":[]},
                {"kind":"Package","instName":"pk"},
                {"kind":"Instance","instName":"u_anon","declKind":"Module"}
            ]""",
        ),
    )

    /** Builds the panel on [diagramScope], switches to a build file and returns the panel with its two diagram actions. */
    private fun diagramPanel(source: RtlumeCompilationSource = RtlumeCompilationSource.BUILD_FILE): Triple<RtlumeHierarchyPanel, AnAction, AnAction> {
        fakeServer.executeCommandResponses = diagramScope
        openTopFileAndWaitForClient()
        val panel = newPanel()
        waitForNodeNamed(panel, "u_top")
        val settings = RtlumeProjectSettings.getInstance(project)
        settings.compilationSource = source
        settings.buildFile = "/nonexistent/rtlume-e3/build.f"
        trustedBefore = TrustedProjects.isProjectTrusted(project)
        TrustedProjects.setProjectTrusted(project, true)
        val actions = panel.contextActionsForTest()
        return Triple(panel, actions.single { it.templateText == "Show Schematic" }, actions.single { it.templateText == "Show State Machines" })
    }

    private fun updated(action: AnAction): Presentation {
        val event = TestActionEvent.createTestEvent(action)
        action.update(event)
        return event.presentation
    }

    private fun enabled(action: AnAction): Boolean = updated(action).isEnabled

    /** Selects [name] and checks the selection really landed on it (a rebuilt tree would leave it empty and make "disabled" assertions vacuous). */
    private fun selectDiagramNode(panel: RtlumeHierarchyPanel, name: String) {
        val tree = selectNodeNamed(panel, name)
        assertSame(tree, panel.currentTree())
        val selected = TreeUtil.getAbstractTreeNode(tree.selectionPath) as? RtlumeHierItemTreeNode
        assertEquals("selection must be on $name", name, selected?.value?.instName)
    }

    fun testDiagramActionsStartTaskWithDeclNameAndModeTitle() {
        val (panel, schematic, fsm) = diagramPanel()
        val started = mutableListOf<Task.Backgroundable>()
        panel.diagramStartForTest = { started.add(it) }
        selectDiagramNode(panel, "u_top")
        for (action in listOf(schematic, fsm)) {
            assertEquals(ActionUpdateThread.EDT, action.actionUpdateThread)
        }

        for ((action, title) in listOf(schematic to "Generating schematic", fsm to "Extracting state machines")) {
            started.clear()
            assertTrue("${action.templateText} must be enabled", enabled(action))
            action.actionPerformed(TestActionEvent.createTestEvent(action))
            val task = started.single() as SchematicTask
            assertEquals("the declName, not the instName u_top", "top_mod", task.top)
            assertEquals(title, task.title)
            RtlumeSchematicState.getInstance(project).running.set(false)
        }
    }

    fun testDiagramActionsAreDisabledOnNonModuleOrUnnamedNodes() {
        val (panel, schematic, fsm) = diagramPanel()
        for (name in listOf("pk", "u_ifc", "u_anon")) {
            selectDiagramNode(panel, name)
            for ((label, action) in listOf("Show Schematic" to schematic, "Show State Machines" to fsm)) {
                val presentation = updated(action)
                assertFalse("$label on $name", presentation.isEnabled)
                assertTrue("$label on $name is greyed out, not hidden", presentation.isVisible)
            }
        }
    }

    fun testDiagramActionPerformedOnNonQualifyingNodesDoesNothing() {
        val (panel, schematic, fsm) = diagramPanel()
        val started = mutableListOf<Task.Backgroundable>()
        panel.diagramStartForTest = { started.add(it) }
        val notifications = captureNotifications()

        // u_ifc has a declName, so it catches a guard that skips the rule. u_anon is a Module with no declName, so it
        // catches a guard that only checks declKind and falls back to the instName. pk is a non-instance.
        for (name in listOf("pk", "u_ifc", "u_anon")) {
            selectDiagramNode(panel, name)
            for (action in listOf(schematic, fsm)) {
                action.actionPerformed(TestActionEvent.createTestEvent(action))
            }
        }

        assertEquals(emptyList<Task.Backgroundable>(), started)
        assertEquals(emptyList<Notification>(), notifications)
    }

    fun testShowSchematicInUntrustedProjectNotifiesUntrustedWithDefaultStart() {
        val (panel, schematic, _) = diagramPanel()
        assertNull("the product default path: no test seam", panel.diagramStartForTest)
        TrustedProjects.setProjectTrusted(project, false)
        assertFalse(TrustedProjects.isProjectTrusted(project))
        selectDiagramNode(panel, "u_top")
        val notifications = captureNotifications()

        schematic.actionPerformed(TestActionEvent.createTestEvent(schematic))

        val n = notifications.single()
        assertTrue(n.content, n.content.contains("runs yosys only in trusted projects"))
    }

    fun testShowSchematicUnderTopFileNotifiesNeedsBuildFile() {
        val (panel, schematic, _) = diagramPanel(RtlumeCompilationSource.TOP_FILE)
        var started = 0
        panel.diagramStartForTest = { started++ }
        selectDiagramNode(panel, "u_top")
        val notifications = captureNotifications()

        schematic.actionPerformed(TestActionEvent.createTestEvent(schematic))

        assertEquals(0, started)
        val n = notifications.single()
        assertTrue(n.content, n.content.contains("change the source to build file"))
    }

    /** e: with no panel built, the push does nothing (and the registry stays empty). */
    fun testActiveInstanceChangedWithoutPanelIsIgnored() {
        fakeServer.executeCommandResponses = selfNestingScope
        openTopFileAndWaitForClient()
        assertNull(RtlumeHierarchyPanel.registeredPanelForTest(project))

        pushActiveInstance("top.top")
        awaitPushHandled()
        assertNull("a push must not build a panel", RtlumeHierarchyPanel.registeredPanelForTest(project))

        // The client still works: a panel built afterwards follows the next push.
        val panel = newPanel()
        waitForNodeNamed(panel, "top")
        pushActiveInstance("top.top", source = "codeLensGotoInstantiation")
        awaitSelected(panel, "top.top")
    }
}
