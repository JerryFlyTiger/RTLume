package dev.rtlume.lsp

import com.intellij.openapi.application.AccessToken
import com.intellij.openapi.application.impl.NonBlockingReadActionImpl
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspClientManagerListener
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.builders.ModuleFixtureBuilder
import com.intellij.testFramework.fixtures.CodeInsightFixtureTestCase
import dev.rtlume.installUltimateObfuscationWorkaround
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared base for M2's heavy-fixture LSP tests (both the real-slang-server
 * ones and the fake-in-process-server ones - see PLAN.md §4 M2 spec 7).
 * Factored out of the original [RtlumeLspIntegrationTest] (M0); see that
 * class's original KDoc for *why* a heavy fixture (own real, disposed
 * project) rather than the light fixture the rest of the suite uses.
 */
abstract class RtlumeHeavyLspTestCase : CodeInsightFixtureTestCase<ModuleFixtureBuilder<*>>() {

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
            RtlumeLspIntegrationProvider.testDescriptorFactory = null
            // Settle server->client EDT work first (e.g. window/showDocument's
            // queued openTextEditor) and the opened-files processing it
            // schedules, while the client still runs. Otherwise that
            // selectionChanged is dispatched after stopClients and the
            // platform starts a fresh slang-server for the "opened" file
            // (PLAN.md §4 M6: the gate-only leak-check failure).
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            NonBlockingReadActionImpl.waitForAsyncTaskCompletion()
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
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
            try {
                PlatformTestUtil.waitWithEventsDispatching(
                    "LSP child process still alive after stopClients",
                    { lspChildProcesses().isEmpty() },
                    // LspClientImpl may wait up to 10 s for `shutdown`, then 1 s before force-killing.
                    20,
                )
            } catch (e: AssertionError) {
                // The wait message is built before waiting, so name the survivors here, then kill them so they
                // neither outlive the JVM nor get excluded from a later test's preexistingChildPids.
                val survivors = lspChildProcesses()
                val names = survivors.map { describe(it) }
                survivors.forEach { it.destroyForcibly() }
                throw AssertionError("${e.message}: $names", e)
            }
        } finally {
            // UsefulTestCase.tearDown() nulls our non-final reference fields (clearFields),
            // so read the token before calling it or finish() never runs.
            val token = errorProcessorToken
            errorProcessorToken = null
            try {
                super.tearDown()
            } finally {
                token?.finish()
            }
        }
    }

    /**
     * Opens [file] and waits (up to [timeoutSeconds]) for an RTLume LSP
     * client to report it as opened, failing the test on timeout or on an
     * unexpected client shutdown. Registers its listener *before* opening
     * the file (see [RtlumeLspIntegrationTest]'s original KDoc for why that
     * ordering matters).
     */
    protected fun openFileAndWaitForLspClient(file: VirtualFile, timeoutSeconds: Int = 30) {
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

                    override fun fileOpened(lspClient: LspClient, openedFile: VirtualFile) {
                        if (openedFile == file) opened.set(true)
                    }
                },
                disposable,
                sendEventsForExistingClients = true,
            )

            FileEditorManager.getInstance(project).openFile(file, true)

            PlatformTestUtil.waitWithEventsDispatching(
                "RTLume LSP client did not open ${file.name} within ${timeoutSeconds}s",
                { opened.get() || shutdown.get() },
                timeoutSeconds,
            )
            assertFalse("LSP client shut down before opening ${file.name}", shutdown.get())
        } finally {
            Disposer.dispose(disposable)
        }
    }

    /**
     * LSP-related descendants of this JVM that did not exist before [setUp]: slang-server, darkfield-lsp and
     * darkfield-analyzer (native binaries, matched by executable path) and the python3 stdio fake server
     * (`stdio_fake_server.py`; its executable is the python interpreter, so it is matched on the command line).
     * A shell-script wrapper would not match. A grandchild whose parent died first is reparented to PID 1 and is no
     * longer a descendant of this JVM, so this leak check cannot see it; the platform's `killProcessTree` normally
     * kills the whole tree.
     *
     * Verified on macOS (2026-10-04, JDK `ProcessHandle.info()` on a shebang python script): `command()` is the
     * Python interpreter and `commandLine()`/`arguments()` include the script path. Linux is an assumption (the JDK
     * reads /proc/<pid>/cmdline there, which should carry the same arguments) and has not been verified.
     */
    protected fun lspChildProcesses(): List<ProcessHandle> =
        ProcessHandle.current().descendants()
            .filter { it.pid() !in preexistingChildPids }
            .filter { isLspProcess(it) }
            .toList()

    private fun isLspProcess(handle: ProcessHandle): Boolean {
        val info = handle.info()
        val command = info.command().orElse("")
        if (lspExecutableSuffixes.any { command.endsWith(it) }) return true
        return info.commandLine().orElse("").contains("stdio_fake_server.py")
    }

    private fun describe(handle: ProcessHandle): String =
        "pid ${handle.pid()}: ${handle.info().commandLine().orElse(handle.info().command().orElse("?"))}"

    private companion object {
        val lspExecutableSuffixes = listOf("/slang-server", "/darkfield-lsp", "/darkfield-analyzer")
    }
}
