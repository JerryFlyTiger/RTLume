package dev.rtlume.project

import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.RtlumeHeavyLspTestCase
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import org.eclipse.lsp4j.ExecuteCommandParams

/**
 * PLAN.md §4 M3a spec 4/6: proves, against a real slang-server v0.3.0
 * process, that (1) the top-file-cleared-on-config-reload bug is real, and
 * (2) [RtlumeTopFileReloadListener]'s re-send actually fixes it.
 *
 * Requires slang-server on PATH; fails (does not skip) if it's missing, same
 * rule as [dev.rtlume.lsp.RtlumeLspIntegrationTest].
 */
class RtlumeRealServerTopFileBugTest : RtlumeHeavyLspTestCase() {

    override fun tearDown() {
        try {
            RtlumeTopFileReloadListener.resendEnabled = true
        } finally {
            super.tearDown()
        }
    }

    private fun getScopesNonEmpty(): Boolean {
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        val scopes = client.sendRequestSync(10_000) { languageServer ->
            languageServer.workspaceService.executeCommand(ExecuteCommandParams("slang.getScopes", listOf("")))
        }
        return scopes is Collection<*> && scopes.isNotEmpty()
    }

    /**
     * Writes a fresh, distinct set of personal defines so each call produces
     * an actual `.slang/local/server.json` content change (a no-op write
     * wouldn't necessarily trigger a new VFS event / config reload).
     */
    private fun triggerConfigReload(marker: String) {
        RtlumeProjectSettings.getInstance(project).defines = listOf("TFB_$marker")
        assertTrue(RtlumePersonalDefinesWriter.write(project))
    }

    fun testTopFileClearedOnConfigReloadIsReproducedWithoutResend() {
        val psiFile = myFixture.addFileToProject("tfb_top.sv", "module top; endmodule\n")
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        RtlumeProjectSettings.getInstance(project).topFile = psiFile.virtualFile.path

        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        PlatformTestUtil.waitWithEventsDispatching(
            "expected slang.getScopes to be non-empty once the client auto-sent setTopLevel",
            ::getScopesNonEmpty,
            15,
        )

        // Disable the workaround, then force a `.slang/**/*.json` reload the
        // same way personal defines normally would - this is exactly the
        // server bug PLAN.md §4 M3a spec 4 documents: `loadConfig()` falls
        // back to `setExplore()` whenever the reloaded config has no `build`,
        // with no equivalent to onWorkspaceDidChangeWatchedFiles's
        // `savedBuildfile` restoration for the top file
        // (`~/Developer/slang-server` `src/SlangServer.cpp:718-724,935-957`).
        RtlumeTopFileReloadListener.resendEnabled = false
        triggerConfigReload("red")

        PlatformTestUtil.waitWithEventsDispatching(
            "expected slang.getScopes to go empty once the config reload cleared the top file (bug reproduction)",
            { !getScopesNonEmpty() },
            15,
        )
    }

    fun testResendFixesTopFileClearedOnConfigReload() {
        val psiFile = myFixture.addFileToProject("tfb_top2.sv", "module top; endmodule\n")
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        RtlumeProjectSettings.getInstance(project).topFile = psiFile.virtualFile.path

        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        PlatformTestUtil.waitWithEventsDispatching(
            "expected slang.getScopes to be non-empty once the client auto-sent setTopLevel",
            ::getScopesNonEmpty,
            15,
        )

        // RtlumeTopFileReloadListener.resendEnabled stays true (the default) -
        // the re-send must restore the top file after the same kind of
        // config reload that testTopFileClearedOnConfigReloadIsReproducedWithoutResend
        // proved clears it.
        triggerConfigReload("green")

        PlatformTestUtil.waitWithEventsDispatching(
            "expected slang.getScopes to become non-empty again once RtlumeTopFileReloadListener re-sent setTopLevel",
            ::getScopesNonEmpty,
            15,
        )
    }
}
