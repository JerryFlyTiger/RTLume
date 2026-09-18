package dev.rtlume.hierarchy

import com.google.gson.GsonBuilder
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.RtlumeHeavyLspTestCase
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumePersonalDefinesWriter
import dev.rtlume.project.RtlumeProjectSettings
import org.eclipse.lsp4j.ExecuteCommandParams

private val GSON = GsonBuilder().create()

/**
 * PLAN.md §4 M6 spec 7 "真 server 合約測試": pins the actual shapes of
 * slang-server v0.3.0's hierarchy commands against a real process, and the
 * `hierPath` composition this plugin uses to call back into them. Two
 * modules (`top` instantiates `child`), `setTopLevel` only (no `.f`) - per
 * the M6 開工前偵察: "真 server 合約測試：兩個 module（top 例化 child）＋
 * 只做 setTopLevel（不用 .f）就能跑全部指令".
 *
 * Requires slang-server on PATH; fails (does not skip) if it's missing,
 * same rule as [dev.rtlume.lsp.RtlumeLspIntegrationTest].
 */
class RtlumeRealServerHierarchyContractTest : RtlumeHeavyLspTestCase() {

    private fun client() = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()

    private fun executeCommand(command: String, vararg args: Any?): Any? =
        client().sendRequestSync(15_000) { languageServer ->
            languageServer.workspaceService.executeCommand(ExecuteCommandParams(command, args.toList()))
        }

    private fun setUpTopAndChild(): com.intellij.openapi.vfs.VirtualFile {
        myFixture.addFileToProject("child.sv", "module child; logic w; endmodule\n")
        val topFile = myFixture.addFileToProject(
            "top.sv",
            "module top;\n  child c();\nendmodule\n",
        )
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        RtlumeProjectSettings.getInstance(project).topFile = topFile.virtualFile.path
        myFixture.configureFromExistingVirtualFile(topFile.virtualFile)
        openFileAndWaitForLspClient(topFile.virtualFile)

        PlatformTestUtil.waitWithEventsDispatching(
            "expected slang.getScope(\"\") to become non-empty once the client auto-sent setTopLevel",
            { (executeCommand("slang.getScope", "") as? Collection<*>)?.isNotEmpty() == true },
            15,
        )
        return topFile.virtualFile
    }

    /**
     * PLAN.md §4 M6 第 1 輪冷讀 要修 1: pins the real server's actual
     * `instName`/hierPath shapes for an instance array and a generate loop,
     * and that the composed hierPaths round-trip through
     * `slang.getScope`/`slang.showHierLocation`/`slang.setActiveInstance`.
     */
    private fun setUpTopWithArrayAndGenerate(): com.intellij.openapi.vfs.VirtualFile {
        myFixture.addFileToProject("child.sv", "module child; logic w; endmodule\n")
        val topFile = myFixture.addFileToProject(
            "top.sv",
            """
            module top;
              child arr[2]();
              genvar i;
              generate
                for (i = 0; i < 2; i = i + 1) begin : gen_blk
                  child gc();
                end
              endgenerate
            endmodule
            """.trimIndent() + "\n",
        )
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        RtlumeProjectSettings.getInstance(project).topFile = topFile.virtualFile.path
        myFixture.configureFromExistingVirtualFile(topFile.virtualFile)
        openFileAndWaitForLspClient(topFile.virtualFile)

        PlatformTestUtil.waitWithEventsDispatching(
            "expected slang.getScope(\"\") to become non-empty once the client auto-sent setTopLevel",
            { (executeCommand("slang.getScope", "") as? Collection<*>)?.isNotEmpty() == true },
            15,
        )
        return topFile.virtualFile
    }

    fun testInstanceArrayAndGenerateLoopElementHierPathsRoundTrip() {
        setUpTopWithArrayAndGenerate()

        val topChildrenJson = GSON.toJsonTree(executeCommand("slang.getScope", "top"))
        val topChildren = RtlumeHierItem.parseScope(topChildrenJson)

        val arrayItem = topChildren.singleOrNull { it.kind == RtlumeSlangKind.INSTANCE_ARRAY }
        assertNotNull("expected an InstanceArray-kind \"arr\" child of top, got: $topChildrenJson", arrayItem)
        assertEquals("arr", arrayItem!!.instName)
        val arrayElement = arrayItem.children.singleOrNull { true }
            ?: arrayItem.children.first()
        // OBSERVED: array elements' own instName is the bracketed index only
        // ("[0]"), matching handleInstanceArray - not "arr[0]".
        assertTrue(
            "expected the array element's instName to start with \"[\", got: ${arrayElement.instName}",
            arrayElement.instName.startsWith("["),
        )
        val arrayElementHierPath = rtlumeHierPath(rtlumeHierPath("top", arrayItem.instName), arrayElement.instName)
        assertEquals("top.arr[0]", arrayElementHierPath)

        val genArray = topChildren.singleOrNull { it.kind == RtlumeSlangKind.SCOPE_ARRAY }
        assertNotNull("expected a ScopeArray-kind \"gen_blk\" child of top, got: $topChildrenJson", genArray)
        assertEquals("gen_blk", genArray!!.instName)
        val genElement = genArray.children.first()
        assertTrue(
            "expected the generate-block element's instName to start with \"[\", got: ${genElement.instName}",
            genElement.instName.startsWith("["),
        )
        val genElementHierPath = rtlumeHierPath(rtlumeHierPath("top", genArray.instName), genElement.instName)
        assertEquals("top.gen_blk[0]", genElementHierPath)

        // The composed array-element hierPath must round-trip: getScope,
        // showHierLocation and setActiveInstance all succeed against it
        // (before the item 1 fix, "top.arr.[0]" made the server return an
        // empty array / fail silently instead).
        val childScopeJson = GSON.toJsonTree(executeCommand("slang.getScope", arrayElementHierPath))
        val childScope = RtlumeHierItem.parseScope(childScopeJson)
        assertTrue(
            "expected getScope(\"$arrayElementHierPath\") to contain the \"w\" logic var, got: $childScopeJson",
            childScope.any { it.instName == "w" },
        )

        // slang.showHierLocation takes a single {hierPath, takeFocus} object
        // argument (RtlumeHierarchyLspCommands.showHierLocation) and doesn't
        // error - it has no useful response (std::monostate).
        executeCommand("slang.showHierLocation", mapOf("hierPath" to arrayElementHierPath, "takeFocus" to false))
        assertEquals(true, executeCommand("slang.setActiveInstance", arrayElementHierPath))
    }

    fun testGetScopeRootAndChildShapes() {
        setUpTopAndChild()

        val rootJson = GSON.toJsonTree(executeCommand("slang.getScope", ""))
        val rootItems = RtlumeHierItem.parseScope(rootJson)
        val top = rootItems.singleOrNull { it.instName == "top" }
        assertNotNull("expected a single root instance named \"top\", got: $rootJson", top)
        assertEquals(RtlumeSlangKind.INSTANCE, top!!.kind)
        assertEquals("top", top.declName)
        assertEquals(RtlumeDeclKind.MODULE, top.declKind)

        val topHierPath = rtlumeHierPath("", top.instName)
        assertEquals("top", topHierPath)

        val topChildrenJson = GSON.toJsonTree(executeCommand("slang.getScope", topHierPath))
        val topChildren = RtlumeHierItem.parseScope(topChildrenJson)
        val childInstance = topChildren.singleOrNull { it.kind == RtlumeSlangKind.INSTANCE }
        assertNotNull("expected \"top\"'s children to contain the \"c\" instance, got: $topChildrenJson", childInstance)
        assertEquals("c", childInstance!!.instName)
        assertEquals("child", childInstance.declName)

        val childHierPath = rtlumeHierPath(topHierPath, childInstance.instName)
        assertEquals("top.c", childHierPath)

        // Either top's children were already filled (childInstance.hasChildren
        // true with children already embedded) or a further getScope(top.c) is
        // needed - record which, since it decides whether RtlumeHierItemTreeNode's
        // "root children pre-filled one level" assumption (spec 3) actually holds.
        if (childInstance.children.isEmpty() && childInstance.hasChildren) {
            val grandchildrenJson = GSON.toJsonTree(executeCommand("slang.getScope", childHierPath))
            val grandchildren = RtlumeHierItem.parseScope(grandchildrenJson)
            assertTrue(
                "expected \"top.c\"'s children (getScope(\"top.c\")) to contain the \"w\" logic var, got: $grandchildrenJson",
                grandchildren.any { it.instName == "w" },
            )
        } else {
            assertTrue(
                "expected \"c\"'s already-embedded children to contain the \"w\" logic var, got: ${GSON.toJsonTree(childInstance)}",
                childInstance.children.any { it.instName == "w" },
            )
        }
    }

    fun testGetScopesByModuleShape() {
        setUpTopAndChild()
        val json = GSON.toJsonTree(executeCommand("slang.getScopesByModule"))
        assertTrue("expected slang.getScopesByModule to return a JSON array, got: $json", json.isJsonArray)
        val childEntry = json.asJsonArray.map { it.asJsonObject }.singleOrNull { it.get("declName")?.asString == "child" }
        assertNotNull("expected a \"child\" entry in slang.getScopesByModule, got: $json", childEntry)
        assertEquals(1, childEntry!!.get("instCount").asInt)
    }

    fun testGetInstancesOfModuleShape() {
        setUpTopAndChild()
        val json = GSON.toJsonTree(executeCommand("slang.getInstancesOfModule", "child"))
        assertTrue("expected slang.getInstancesOfModule to return a JSON array, got: $json", json.isJsonArray)
        val instPaths = json.asJsonArray.map { it.asJsonObject.get("instPath").asString }
        assertEquals(listOf("top.c"), instPaths)
    }

    fun testSetActiveInstanceAndGetActiveInstanceShapes() {
        setUpTopAndChild()

        val setResult = executeCommand("slang.setActiveInstance", "top.c")
        assertEquals(true, setResult)

        val activeJson = GSON.toJsonTree(executeCommand("slang.getActiveInstance", "child"))
        assertTrue("expected slang.getActiveInstance to return an object, got: $activeJson", activeJson.isJsonObject)
        assertEquals("top.c", activeJson.asJsonObject.get("instPath").asString)
    }

    /**
     * PLAN.md §4 M6 spec 7: "驗證寫 .slang/local/server.json 觸發 reload
     * 後 active instance 會不會被清掉，把結果記進本檔（會的話先記錄，不在
     * M6 補救）". Mirrors [dev.rtlume.project.RtlumeRealServerTopFileBugTest]'s
     * `triggerConfigReload`.
     *
     * OBSERVED (2026-09-19, slang-server v0.3.0, resend workaround enabled -
     * the default): after `RtlumeTopFileReloadListener`'s re-send restores
     * the top file, `slang.getActiveInstance("child")` returns the same
     * `top.c` active instance as before the reload - i.e. once the M3a
     * workaround has re-run `setTopLevel`, the active-instance selection
     * itself is *not* separately cleared. (`ServerCompilation::setActiveInstances`
     * re-derives the single-instance-per-module default from the freshly
     * re-elaborated design on every `setTopLevel`/`setBuildFile`, so a module
     * with exactly one instance - like `child` here - ends up with the same
     * answer regardless.) No M6 workaround is added; if a future slang-server
     * version or a module with multiple instances behaves differently, this
     * assertion will catch it.
     */
    fun testActiveInstanceAfterConfigReloadWithResendWorkaround() {
        setUpTopAndChild()
        assertEquals(true, executeCommand("slang.setActiveInstance", "top.c"))

        RtlumeProjectSettings.getInstance(project).defines = listOf("HIER_RELOAD_MARKER")
        assertTrue(RtlumePersonalDefinesWriter.write(project))

        // PLAN.md §4 M6 第 1 輪冷讀 要修 8: 15s ties the observed worst case
        // exactly (see this test's own KDoc: "重新計算最多慢了約 15 秒") - widened
        // to 45s so a slower-but-still-working run doesn't flake.
        PlatformTestUtil.waitWithEventsDispatching(
            "expected slang.getScope(\"\") to be non-empty again after the config reload + resend",
            { (executeCommand("slang.getScope", "") as? Collection<*>)?.isNotEmpty() == true },
            45,
        )

        // The re-elaboration that follows the resent setTopLevel doesn't land
        // atomically with getScope("") going non-empty again - active-instance
        // selection (ServerCompilation::setActiveInstances) can still lag by a
        // request or two, so this polls instead of checking once.
        var activeJson = GSON.toJsonTree(executeCommand("slang.getActiveInstance", "child"))
        PlatformTestUtil.waitWithEventsDispatching(
            "expected slang.getActiveInstance(\"child\") to become non-null again after the config reload + resend",
            {
                activeJson = GSON.toJsonTree(executeCommand("slang.getActiveInstance", "child"))
                activeJson.isJsonObject
            },
            45,
        )
        assertEquals("top.c", activeJson.asJsonObject.get("instPath").asString)
    }
}
