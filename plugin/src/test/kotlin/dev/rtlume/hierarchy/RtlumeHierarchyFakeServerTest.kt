package dev.rtlume.hierarchy

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.tree.TreeUtil
import dev.rtlume.lsp.RtlumeFakeServerLspTestCase
import dev.rtlume.lsp.RtlumeLspClientDescriptor
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeCompilationSourceSync
import dev.rtlume.project.RtlumeProjectSettings
import org.eclipse.lsp4j.ExecuteCommandParams

/**
 * PLAN.md §4 M6 spec 7 "假 server" scenarios: an in-process
 * [dev.rtlume.lsp.RtlumeFakeLspServer] stands in for slang-server, its
 * `executeCommand` responses configured per command name
 * ([dev.rtlume.lsp.RtlumeFakeLspServer.executeCommandResponses], spec 6).
 */
/** Compares [request]'s arguments against JSON, not raw types - the fake server's own `executeCommand` may deserialize `Object`-typed args as lsp4j `JsonElement`s rather than plain Kotlin types (the same asymmetry [RtlumeHierarchyLspCommands]'s KDoc documents for responses). */
private val TEST_GSON = GsonBuilder().create()

class RtlumeHierarchyFakeServerTest : RtlumeFakeServerLspTestCase() {

    private fun openTopFileAndWaitForClient(): com.intellij.openapi.vfs.VirtualFile {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        RtlumeProjectSettings.getInstance(project).topFile = psiFile.virtualFile.path
        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)
        return psiFile.virtualFile
    }

    private fun waitForTree(panel: RtlumeHierarchyPanel): Tree {
        PlatformTestUtil.waitWithEventsDispatching(
            "RTLume hierarchy tree was never built",
            { panel.currentTree() != null },
            15,
        )
        return panel.currentTree()!!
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
     */
    private fun waitForNodeNamed(tree: Tree, instName: String): RtlumeHierItemTreeNode {
        PlatformTestUtil.waitWithEventsDispatching(
            "no node named \"$instName\" ever appeared in the tree",
            { nodeNamed(tree, instName) != null },
            15,
        )
        return nodeNamed(tree, instName)!!
    }

    private fun selectNodeNamed(tree: Tree, instName: String) {
        waitForNodeNamed(tree, instName)
        for (row in 0 until tree.rowCount) {
            val path = tree.getPathForRow(row)
            val node = TreeUtil.getAbstractTreeNode(path) as? RtlumeHierItemTreeNode
            if (node?.value?.instName == instName) {
                tree.selectionPath = path
                return
            }
        }
        fail("no node named \"$instName\" in the visible tree")
    }

    /** PLAN.md §4 M6 第 1 輪冷讀 要修 5: pins which of the two empty-state cards this scenario shows, not just "no tree". */
    fun testNoneCompilationSourceShowsEmptyStateWithoutTree() {
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.NONE
        val panel = RtlumeHierarchyPanel(project)
        assertNull("no client is running and no compilation source is set - the tree must never be built", panel.currentTree())
        assertEquals(RtlumeHierarchyPanel.CARD_NONE, panel.currentCardForTest())
    }

    /** PLAN.md §4 M6 第 1 輪冷讀 要修 5: distinct from [testNoneCompilationSourceShowsEmptyStateWithoutTree] - a compilation source is set, but no client is running. */
    fun testNoRunningClientShowsEmptyStateWithoutTree() {
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        RtlumeProjectSettings.getInstance(project).topFile = "/does/not/matter.sv"
        val panel = RtlumeHierarchyPanel(project)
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

        val panel = RtlumeHierarchyPanel(project)
        val tree = waitForTree(panel)

        assertNotNull("expected a root-level \"top\" instance node", waitForNodeNamed(tree, "top"))
        assertNotNull("expected a root-level \"pkg\" package node", waitForNodeNamed(tree, "pkg"))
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

        val panel = RtlumeHierarchyPanel(project)
        val tree = waitForTree(panel)
        waitForNodeNamed(tree, "top")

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

        // Collapsing and re-expanding must not re-fetch - RtlumeHierItemTreeNode
        // caches the once-fetched children (PLAN.md §4 M6 spec 3).
        tree.collapseRow(0)
        PlatformTestUtil.expand(tree, 0)
        PlatformTestUtil.waitWithEventsDispatching("tree settled after re-expand", { true }, 2)
        assertEquals(afterFirstExpand, fakeServer.executeCommandRequests.count { it.command == "slang.getScope" })
    }

    fun testEnterNavigatesToShowHierLocationWithCorrectParams() {
        fakeServer.executeCommandResponses = mapOf(
            "slang.getScope" to JsonParser.parseString(
                """[{"kind":"Instance","instName":"top","declName":"top","declKind":"Module","hasChildren":false,"children":[]}]""",
            ),
        )
        openTopFileAndWaitForClient()

        val panel = RtlumeHierarchyPanel(project)
        val tree = waitForTree(panel)
        selectNodeNamed(tree, "top")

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
     * PLAN.md §4 M6 第 1 輪冷讀 要修 6: [RtlumeCompilationSourceSync.sendCommand]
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

        val panel = RtlumeHierarchyPanel(project)
        // Anchor the baseline after the initial fetch has actually landed:
        // waitForTree only sees the synchronously-created tree, and a late
        // initial getScope("") would otherwise satisfy the wait below even
        // with no refresh topic at all (PLAN.md §4 M6 第 2 輪冷讀 item 1).
        waitForNodeNamed(waitForTree(panel), "top")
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
        openTopFileAndWaitForClient()

        val panel = RtlumeHierarchyPanel(project)
        val tree = waitForTree(panel)
        waitForNodeNamed(tree, "top")
        PlatformTestUtil.expand(tree, 0)
        selectNodeNamed(tree, "c")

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

        val panel = RtlumeHierarchyPanel(project)
        val tree = waitForTree(panel)
        selectNodeNamed(tree, "target")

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

        val panel = RtlumeHierarchyPanel(project)
        val tree = waitForTree(panel)
        waitForNodeNamed(tree, "arr")
        PlatformTestUtil.expand(tree, 0)
        selectNodeNamed(tree, "[0]")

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
}
