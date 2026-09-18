package dev.rtlume.project

import com.google.gson.Gson
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.RtlumeHeavyLspTestCase
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import org.eclipse.lsp4j.ExecuteCommandParams
import com.intellij.platform.lsp.api.LspClientManager

/**
 * PLAN.md §4 M3a spec 6's "真 server" scenarios (excluding the top-file
 * config-reload bug, covered separately by [RtlumeRealServerTopFileBugTest]):
 * build-file mode actually elaborates, personal defines take effect, and the
 * `--single-unit` finding for spec 6's third bullet.
 *
 * Requires slang-server on PATH; fails (does not skip) if it's missing, same
 * rule as [dev.rtlume.lsp.RtlumeLspIntegrationTest].
 */
class RtlumeRealServerCompilationSourceTest : RtlumeHeavyLspTestCase() {

    private fun getScopes(): Any? {
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        return client.sendRequestSync(10_000) { languageServer ->
            languageServer.workspaceService.executeCommand(ExecuteCommandParams("slang.getScopes", listOf("")))
        }
    }

    /**
     * PLAN.md §4 M3a spec 2: [RtlumeCompilationSourceSync.onServerInitialized]
     * sends `slang.setBuildFile` automatically once the client initializes -
     * proven end-to-end (not by calling the command directly, like M0's
     * [dev.rtlume.lsp.RtlumeLspIntegrationTest]).
     */
    fun testBuildFileModeElaboratesAutomaticallyOnServerInitialized() {
        val psiFile = myFixture.addFileToProject("cs_top.sv", "module top; endmodule\n")
        val buildFile = myFixture.addFileToProject("cs_top.f", "cs_top.sv\n")

        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.BUILD_FILE
        RtlumeProjectSettings.getInstance(project).buildFile = buildFile.virtualFile.path

        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        var scopes: Any? = null
        PlatformTestUtil.waitWithEventsDispatching(
            "expected slang.getScopes to eventually return a non-empty list once the client auto-sent setBuildFile",
            {
                scopes = getScopes()
                scopes is Collection<*> && (scopes as Collection<*>).isNotEmpty()
            },
            15,
        )
        val json = Gson().toJson(scopes)
        assertTrue("expected an instance named 'top' in slang.getScopes, got: $json", json.contains("\"instName\":\"top\""))
    }

    /** PLAN.md §4 M3a spec 6: "define 生效". */
    fun testPersonalDefineChangesDiagnostics() {
        val psiFile = myFixture.addFileToProject(
            "cs_define.sv",
            "module top;\n`ifdef CS_FOO\nmodule_body_syntax_error_marker\n`endif\nendmodule\n",
        )
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        fun hasSyntaxError() = myFixture.doHighlighting().any { it.severity == HighlightSeverity.ERROR }
        // Before the define: the `ifdef CS_FOO block is compiled out, no error.
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        Thread.sleep(500)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertFalse("expected no error before CS_FOO is defined (the `ifdef block is compiled out)", hasSyntaxError())

        RtlumeProjectSettings.getInstance(project).defines = listOf("CS_FOO")
        assertTrue("RtlumePersonalDefinesWriter.write should succeed", RtlumePersonalDefinesWriter.write(project))

        PlatformTestUtil.waitWithEventsDispatching(
            "expected an error once CS_FOO is defined and the `ifdef block is compiled in",
            { hasSyntaxError() },
            15,
        )
    }

    /**
     * PLAN.md §4 M3a spec 6: "--single-unit 定案". Two files (one `` `define ``,
     * one use), both listed in the build file, with/without --single-unit.
     * Real-server finding (recorded for PLAN.md): once both files are listed
     * in the build file, slang-server elaborates them as a shared
     * preprocessor/compilation pass regardless of --single-unit - the flag
     * made no observable difference to the cross-file `` `define `` false
     * positive in either direction. --single-unit only matters (per M2's
     * original informal check) for files that are *not* all listed in the
     * build file - out of scope for M3a (PLAN.md §4 M3「決定」: that's an M5
     * `.f`-parser problem).
     */
    fun testSingleUnitMakesNoObservableDifferenceOnceFilesAreListedInBuildFile() {
        assertNoFalsePositiveForListedFiles(singleUnit = false)
        assertNoFalsePositiveForListedFiles(singleUnit = true)
    }

    private fun assertNoFalsePositiveForListedFiles(singleUnit: Boolean) {
        val suffix = if (singleUnit) "su" else "plain"
        myFixture.addFileToProject("cs_macros_$suffix.svh", "`define CS_BAR_$suffix 1\n")
        val design = myFixture.addFileToProject(
            "cs_design_$suffix.sv",
            "module top_$suffix;\n  localparam int x = `CS_BAR_$suffix;\nendmodule\n",
        )
        val buildFileText = buildString {
            if (singleUnit) appendLine("--single-unit")
            appendLine("cs_macros_$suffix.svh")
            appendLine("cs_design_$suffix.sv")
        }
        val buildFile = myFixture.addFileToProject("cs_build_$suffix.f", buildFileText)

        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.BUILD_FILE
        RtlumeProjectSettings.getInstance(project).buildFile = buildFile.virtualFile.path

        myFixture.configureFromExistingVirtualFile(design.virtualFile)
        openFileAndWaitForLspClient(design.virtualFile)

        // A client may already be running from an earlier call in this same
        // test (RtlumeCompilationSourceSync.onServerInitialized only fires
        // once, at initialize) - explicitly (re)send the build file the same
        // way the settings page's Apply would, matching production spec 2(b).
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        RtlumeCompilationSourceSync.onApply(project, client)

        // Give setBuildFile + re-elaboration + diagnostics time to settle, then
        // assert no "unknown macro" false positive shows up.
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        Thread.sleep(1500)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        val highlights = myFixture.doHighlighting()
        assertTrue(
            "(--single-unit=$singleUnit) expected no 'unknown macro' false positive once both files are " +
                "listed in the build file, got: ${highlights.map { it.description }}",
            highlights.none { it.description?.contains("unknown macro") == true },
        )
    }
}
