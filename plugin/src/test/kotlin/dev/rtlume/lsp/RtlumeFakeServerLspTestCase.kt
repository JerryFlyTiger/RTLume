package dev.rtlume.lsp

import com.intellij.openapi.application.impl.NonBlockingReadActionImpl
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspCommunicationChannel
import com.intellij.testFramework.PlatformTestUtil

/**
 * Shared base for M2's in-process-fake-server tests (PLAN.md §4 M2 spec 7):
 * [RtlumeFakeServerFeatureTest] and [RtlumeFalsePositiveDiagnosticsFakeServerTest].
 *
 * Owns the [RtlumeFakeLspServer] instance and, critically, the teardown
 * ordering: any still-running client must be stopped *before* the fake
 * server is killed, while it's still around to answer the graceful
 * `shutdown` RPC instantly - otherwise every test that ends with a live
 * client (most of them - only the crash tests don't) pays the same ~10s
 * `shutdownExitDisconnect` stall documented on
 * [RtlumeFakeServerFeatureTest.testCrashNotifiesImmediatelyWithoutOpeningAnotherFile],
 * just in tearDown instead of in the test body, and the platform's
 * thread-leak check catches the still-blocked pooled thread (this bit a
 * fake-server test class that stopped the server first and relied on
 * [RtlumeHeavyLspTestCase]'s own `stopClients` call in `tearDown` to notice
 * the dead client afterwards - too late, the fake server was already gone).
 * Already-crashed clients (state ShutdownUnexpectedly) are removed by
 * `stopClients` without any RPC - see LspClientManagerImpl.ensureServerStopped,
 * whose early return for an already-shutdown state happens after (not
 * before) it updates the tracked client list.
 */
abstract class RtlumeFakeServerLspTestCase : RtlumeHeavyLspTestCase() {

    protected lateinit var fakeServer: RtlumeFakeLspServer

    override fun setUp() {
        super.setUp()
        fakeServer = RtlumeFakeLspServer()
    }

    override fun tearDown() {
        try {
            try {
                // Same settle as RtlumeHeavyLspTestCase.tearDown, but before stopClients: a file a test opened last
                // (e.g. a navigation target) must reach the still-running client now, not start a fresh one
                // afterwards. A throwing event handler must not skip stopClients (see the ordering note above).
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                NonBlockingReadActionImpl.waitForAsyncTaskCompletion()
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            } finally {
                LspClientManager.getInstance(project).stopClients(RtlumeLspIntegrationProvider::class.java)
            }
            PlatformTestUtil.waitWithEventsDispatching(
                "expected the RTLume LSP client list to be empty before tearing down the fake server",
                { LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).isEmpty() },
                15,
            )
        } finally {
            try {
                fakeServer.stop()
            } finally {
                super.tearDown()
            }
        }
    }

    protected fun installFakeServer() {
        fakeServer.start()
        RtlumeLspIntegrationProvider.testDescriptorFactory = { project ->
            RtlumeLspClientDescriptor(project, "unused-in-fake-server-tests", LspCommunicationChannel.Socket(fakeServer.port, startProcess = false))
        }
    }
}
