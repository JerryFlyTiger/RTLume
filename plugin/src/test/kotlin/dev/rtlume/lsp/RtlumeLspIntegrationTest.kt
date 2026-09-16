package dev.rtlume.lsp

import com.google.gson.Gson
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.AccessToken
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspClientManagerListener
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.builders.ModuleFixtureBuilder
import com.intellij.testFramework.fixtures.CodeInsightFixtureTestCase
import dev.rtlume.installUltimateObfuscationWorkaround
import org.eclipse.lsp4j.ExecuteCommandParams
import java.util.concurrent.atomic.AtomicBoolean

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
 * Uses a HEAVY fixture ([CodeInsightFixtureTestCase]), not the light
 * fixture [dev.rtlume.RtlumePlatformTestCase] the rest of the suite uses:
 * light-fixture projects are cached and reused across test *classes* for
 * speed, so an LSP client started by one class's files was observed leaking
 * into this class's listeners (a spurious ~0.5s "pass" with no real wait).
 * A heavy fixture gets its own real, disposed-after-the-test project.
 * `stopClients` in [tearDown] additionally makes sure no slang-server
 * process outlives this test.
 */
class RtlumeLspIntegrationTest : CodeInsightFixtureTestCase<ModuleFixtureBuilder<*>>() {

    private var errorProcessorToken: AccessToken? = null

    /** Child processes that existed before this test, so the leak check only sees servers this test started. */
    private var preexistingChildPids: Set<Long> = emptySet()

    override fun setUp() {
        preexistingChildPids = ProcessHandle.current().descendants().map { it.pid() }.toList().toSet()
        errorProcessorToken = installUltimateObfuscationWorkaround()
        super.setUp()
    }

    override fun tearDown() {
        try {
            // Not wrapped in runCatching: failures here must turn the test red.
            // stopClients removes clients from getClients() synchronously and
            // kills the process asynchronously, so the clients-empty wait alone
            // cannot catch a leaked process; the descendant-process wait can.
            LspClientManager.getInstance(project).stopClients(RtlumeLspIntegrationProvider::class.java)
            PlatformTestUtil.waitWithEventsDispatching(
                "RTLume LSP client(s) did not stop before tearDown",
                { LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).isEmpty() },
                10,
            )
            PlatformTestUtil.waitWithEventsDispatching(
                "slang-server child process still alive after stopClients",
                { slangServerChildProcesses().isEmpty() },
                // LspClientImpl may wait up to 10 s for `shutdown`, then 1 s before force-killing.
                20,
            )
        } finally {
            try {
                super.tearDown()
            } finally {
                errorProcessorToken?.finish()
                errorProcessorToken = null
            }
        }
    }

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

        // Register ONE listener covering fileOpened + diagnosticsReceived +
        // shutdown BEFORE opening the file. Registering a fresh listener
        // for diagnostics only after waiting for fileOpened is a race:
        // slang-server published diagnostics ~6ms after didOpen in
        // practice (idea.log), long before a second listener could exist,
        // and sendEventsForExistingClients replays client/file state, not
        // past diagnosticsReceived events - so a second listener would
        // wait out its full timeout for an event that already happened.
        val opened = AtomicBoolean(false)
        val diagnosticsReceived = AtomicBoolean(false)
        val shutdown = AtomicBoolean(false)
        val disposable = Disposer.newDisposable()
        try {
            LspClientManager.getInstance(project).addListener(
                object : LspClientManagerListener {
                    override fun serverStateChanged(lspClient: LspClient) {
                        if (lspClient.state == LspServerState.ShutdownNormally ||
                            lspClient.state == LspServerState.ShutdownUnexpectedly
                        ) {
                            shutdown.set(true)
                        }
                    }

                    override fun fileOpened(lspClient: LspClient, file: VirtualFile) {
                        if (file == psiFile.virtualFile) opened.set(true)
                    }

                    override fun diagnosticsReceived(lspClient: LspClient, file: VirtualFile) {
                        if (file == psiFile.virtualFile) diagnosticsReceived.set(true)
                    }
                },
                disposable,
                sendEventsForExistingClients = true,
            )

            FileEditorManager.getInstance(project).openFile(psiFile.virtualFile, true)

            PlatformTestUtil.waitWithEventsDispatching(
                "RTLume LSP client did not open design.sv and publish diagnostics for it within 30s",
                { (opened.get() && diagnosticsReceived.get()) || shutdown.get() },
                30,
            )
            assertFalse("LSP client shut down before publishing diagnostics", shutdown.get())
        } finally {
            Disposer.dispose(disposable)
        }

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

        val opened = AtomicBoolean(false)
        val shutdown = AtomicBoolean(false)
        val disposable = Disposer.newDisposable()
        try {
            LspClientManager.getInstance(project).addListener(
                object : LspClientManagerListener {
                    override fun serverStateChanged(lspClient: LspClient) {
                        if (lspClient.state == LspServerState.ShutdownNormally ||
                            lspClient.state == LspServerState.ShutdownUnexpectedly
                        ) {
                            shutdown.set(true)
                        }
                    }

                    override fun fileOpened(lspClient: LspClient, file: VirtualFile) {
                        if (file == psiFile.virtualFile) opened.set(true)
                    }
                },
                disposable,
                sendEventsForExistingClients = true,
            )

            FileEditorManager.getInstance(project).openFile(psiFile.virtualFile, true)

            PlatformTestUtil.waitWithEventsDispatching(
                "RTLume LSP client did not open design2.sv within 30s",
                { opened.get() || shutdown.get() },
                30,
            )
            assertFalse("LSP client shut down before opening design2.sv", shutdown.get())
        } finally {
            Disposer.dispose(disposable)
        }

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

    /**
     * slang-server descendants of this JVM that did not exist before [setUp].
     * Matches the native binary by executable path; a shell-script wrapper would not match.
     */
    private fun slangServerChildProcesses(): List<ProcessHandle> =
        ProcessHandle.current().descendants()
            .filter { it.pid() !in preexistingChildPids }
            .filter { it.info().command().orElse("").endsWith("/slang-server") }
            .toList()
}
