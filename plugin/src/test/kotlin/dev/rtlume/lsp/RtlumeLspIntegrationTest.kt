package dev.rtlume.lsp

import com.google.gson.Gson
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.testFramework.PlatformTestUtil
import org.eclipse.lsp4j.ExecuteCommandParams

/**
 * M0 D3 spike: drives a REAL slang-server process (must be on PATH; this
 * test fails, it does not skip, if it isn't found - see PLAN.md §4 M2 for
 * the same rule applied to the future CI integration tests).
 *
 * Covers the M0 checklist (PLAN.md §4):
 *  1. slang-server starts and reports diagnostics for an undeclared net.
 *  3. workspace/executeCommand (slang.setBuildFile) round-trips and takes
 *     effect (an elaborated design is observable via slang.getScopes).
 *
 * See [RtlumeHeavyLspTestCase] for why this uses a heavy fixture rather than
 * the light fixture the rest of the suite uses, and for the shared
 * setUp/tearDown/leak-check machinery. [RtlumeRealServerFeatureTest] covers
 * the M2-specific real-server scenarios (multi-file find usages/rename,
 * `.svh` diagnostics filtering, hover).
 */
class RtlumeLspIntegrationTest : RtlumeHeavyLspTestCase() {

    fun testServerStartsAndReportsDiagnosticForImplicitNet() {
        val psiFile = myFixture.addFileToProject(
            "design.sv",
            // A continuous assignment referencing an undeclared signal is a
            // confirmed-working diagnostic case (verified both over raw
            // stdio, see dev/probes/slang_setbuildfile_probe.py, and via this
            // exact class's own idea.log: slang-server publishes it ~6ms
            // after didOpen). Trailing newline avoids the unrelated
            // "newline-eof" warning diagnostic.
            "module top(input logic a, output logic y);\n  assign y = a & undeclared_sig;\nendmodule\n",
        )
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)

        openFileAndWaitForLspClient(psiFile.virtualFile)

        var highlights = myFixture.doHighlighting()
        if (highlights.none { it.description == "use of undeclared identifier 'undeclared_sig'" }) {
            // The diagnostics-received event fired before applyServerHighlightings'
            // async onResponseReceived scheduled a highlighting refresh in some
            // runs; give the daemon one more event-pumped chance to pick it up.
            PlatformTestUtil.waitWithEventsDispatching(
                "highlighting pass never reflected slang-server's 'undeclared_sig' diagnostic",
                {
                    highlights = myFixture.doHighlighting()
                    highlights.any { it.description == "use of undeclared identifier 'undeclared_sig'" }
                },
                10,
            )
        }

        val undeclaredSigError = highlights.firstOrNull { it.description == "use of undeclared identifier 'undeclared_sig'" }
        assertNotNull(
            "expected a highlighting entry with the exact message slang-server sent " +
                "(\"use of undeclared identifier 'undeclared_sig'\"); got: ${highlights.map { it.description }}",
            undeclaredSigError,
        )
        assertEquals(HighlightSeverity.ERROR, undeclaredSigError!!.severity)
    }

    fun testExecuteCommandSetBuildFileRoundTrips() {
        val psiFile = myFixture.addFileToProject("design2.sv", "module top; endmodule\n")
        val buildFile = myFixture.addFileToProject("design2.f", "design2.sv\n")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)

        openFileAndWaitForLspClient(psiFile.virtualFile)

        val client = LspClientManager.getInstance(project)
            .getClients(RtlumeLspIntegrationProvider::class.java)
            .first()

        // slang-server's SlangServer::setBuildFile takes a filesystem PATH,
        // not a URI, despite the Neovim client's misleading `uri` param
        // name (verified with dev/probes/slang_setbuildfile_probe.py: a URI
        // argument produces a "No such file or directory" window/showMessage
        // and setBuildFile has no observable effect; a path argument works).
        val buildFilePath = buildFile.virtualFile.path
        client.sendRequestSync(10_000) { languageServer ->
            languageServer.workspaceService.executeCommand(
                ExecuteCommandParams("slang.setBuildFile", listOf(buildFilePath)),
            )
        }

        // Assert the effect, not just that the round trip didn't throw: a
        // failed setBuildFile also "succeeds" at the JSON-RPC level (the
        // server replies normally and only reports the failure via a
        // window/showMessage notification, which the built-in LSP client
        // API doesn't expose a hook for - Lsp4jClient.showMessage is
        // `final override`, so we can't intercept it by subclassing). We
        // instead query slang.getScopes, which only returns the elaborated
        // "top" module once setBuildFile has actually taken effect
        // (confirmed with the same probe script: empty list for a failed
        // setBuildFile, a scope tree containing "top" for a successful one).
        val scopes = client.sendRequestSync(10_000) { languageServer ->
            languageServer.workspaceService.executeCommand(
                ExecuteCommandParams("slang.getScopes", listOf("")),
            )
        }
        assertTrue(
            "expected slang.getScopes to return a list, got ${scopes?.javaClass}",
            scopes is Collection<*>,
        )
        assertFalse(
            "slang.getScopes returned an empty list; setBuildFile did not take effect",
            (scopes as Collection<*>).isEmpty(),
        )
        val scopesJson = Gson().toJson(scopes)
        assertTrue(
            "expected an instance named 'top' in slang.getScopes after setBuildFile, got: $scopesJson",
            scopesJson.contains("\"instName\":\"top\""),
        )
    }
}
