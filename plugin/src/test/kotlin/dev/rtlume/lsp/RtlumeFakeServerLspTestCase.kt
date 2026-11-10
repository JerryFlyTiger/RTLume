package dev.rtlume.lsp

import com.intellij.openapi.application.impl.NonBlockingReadActionImpl
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspCommunicationChannel
import com.intellij.testFramework.PlatformTestUtil

/**
 * Shared base for the in-process-fake-server tests (PLAN.md §4 M2 spec 7): every test class that extends this base.
 *
 * Owns the [RtlumeFakeLspServer] instance and the teardown ordering. The platform's `stopClients` only
 * removes the client from the tracked list synchronously; the graceful `shutdown` -> `exit` -> disconnect
 * sequence (`LspClientImpl.shutdownAndExit`) runs afterwards on a pooled thread. So tearDown is:
 *
 *  0. wait for delayed `executeCommand`s to finish (the launcher is single-threaded, `shutdown` queues behind them);
 *  1. `stopClients`, then wait for the client list to be empty;
 *  2. wait until the fake server's connection is closed ([RtlumeFakeLspServer.hasOpenConnection] is false),
 *     i.e. only the tail after disconnect is left, which the probe's 3 s grace covers;
 *  3. only then `fakeServer.stop()`.
 *
 * Without step 2 the socket is closed while the pooled thread still waits for the `shutdown` response: it
 * blocks for the platform's 10 s timeout (`shutdown request failed` in the log), slowing the suite and
 * letting the platform's thread-leak check catch the blocked thread. Step 2 waits at most 5 s (less than the
 * platform's 10 s) so a regression is a named failure, and after `stop()` a probe checks that no thread is
 * still inside `LspClientImpl.shutdownAndExit`.
 * Already-crashed clients (state ShutdownUnexpectedly) are removed by `stopClients` without any RPC - see
 * LspClientManagerImpl.ensureServerStopped, whose early return for an already-shutdown state happens after
 * (not before) it updates the tracked client list. The crash tests stall ~10s in `shutdownExitDisconnect` as
 * documented on [RtlumeFakeServerFeatureTest.testCrashNotifiesImmediatelyWithoutOpeningAnotherFile].
 */
abstract class RtlumeFakeServerLspTestCase : RtlumeHeavyLspTestCase() {

    protected lateinit var fakeServer: RtlumeFakeLspServer

    override fun setUp() {
        super.setUp()
        fakeServer = RtlumeFakeLspServer()
    }

    override fun tearDown() {
        var failure: Throwable? = null
        try {
            try {
                // Same settle as RtlumeHeavyLspTestCase.tearDown, but before stopClients: a file a test opened last
                // (e.g. a navigation target) must reach the still-running client now, not start a fresh one
                // afterwards. A throwing event handler must not skip stopClients (see the ordering note above).
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                NonBlockingReadActionImpl.waitForAsyncTaskCompletion()
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                // The fake server's lsp4j launcher is single-threaded: the client's `shutdown` queues behind a
                // still-sleeping delayed command, so wait for those first. Clearing the delay map makes queued
                // commands complete at once instead of each sleeping again; the one already asleep is waited out
                // by the limit. The limit uses the largest delay ever set, because a test may have changed the
                // map while a command was asleep.
                fakeServer.executeCommandDelaysMillis = emptyMap()
                val limitSeconds = (fakeServer.maxDelayEverMillis + 999) / 1000 + 5
                PlatformTestUtil.waitWithEventsDispatching(
                    "slowed executeCommand still running at tearDown",
                    { fakeServer.executeCommandCompleted.get() >= fakeServer.executeCommandRequests.size },
                    limitSeconds.toInt(),
                )
            } catch (t: Throwable) {
                failure = t
            } finally {
                try {
                    LspClientManager.getInstance(project).stopClients(RtlumeLspIntegrationProvider::class.java)
                } catch (t: Throwable) {
                    failure?.addSuppressed(t) ?: run { failure = t }
                }
            }
            PlatformTestUtil.waitWithEventsDispatching(
                "expected the RTLume LSP client list to be empty before tearing down the fake server",
                { LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).isEmpty() },
                15,
            )
            PlatformTestUtil.waitWithEventsDispatching(
                "fake server connection still open after stopClients",
                { !fakeServer.hasOpenConnection },
                5,
            )
        } catch (t: Throwable) {
            failure?.addSuppressed(t) ?: run { failure = t }
        } finally {
            try {
                fakeServer.stop()
                assertNoShutdownBlocked()
            } catch (t: Throwable) {
                failure?.addSuppressed(t) ?: run { failure = t }
            } finally {
                try {
                    super.tearDown()
                } catch (t: Throwable) {
                    failure?.addSuppressed(t) ?: run { failure = t }
                }
            }
        }
        failure?.let { throw it }
    }

    private fun isShutdownFrame(className: String, methodName: String): Boolean =
        className == LSP_CLIENT_IMPL && methodName.startsWith(SHUTDOWN_AND_EXIT)

    private fun shutdownThreads(): List<String> =
        Thread.getAllStackTraces().filter { (_, st) ->
            st.any { isShutdownFrame(it.className, it.methodName) }
        }.map { it.key.name }

    /**
     * After [RtlumeFakeLspServer.stop]: no thread may still be inside the platform's `shutdownAndExit` (its
     * lambda frame is `shutdownAndExit$lambda$0`, hence the prefix match). Such a thread is waiting out the
     * 10 s `shutdown` timeout against the socket we just closed.
     */
    private fun assertNoShutdownBlocked() {
        // Positive control: the frame strings must name a real platform class and method, or the probe is always green.
        // Only the lambda counts: it is the frame the pooled thread actually runs. The plain `shutdownAndExit` also
        // exists, so accepting it would let an exact-name matcher pass here while never matching a pooled thread.
        val clazz = try {
            Class.forName(LSP_CLIENT_IMPL, false, this::class.java.classLoader)
        } catch (e: ClassNotFoundException) {
            throw IllegalStateException("$LSP_CLIENT_IMPL not found; update the probe's frame name", e)
        }
        check(clazz.declaredMethods.any { it.name.contains("\$lambda") && isShutdownFrame(LSP_CLIENT_IMPL, it.name) }) {
            "$LSP_CLIENT_IMPL has no $SHUTDOWN_AND_EXIT\$lambda* method any more; update the probe's frame name"
        }
        val deadline = System.nanoTime() + 3_000_000_000L
        var stuck: List<String>
        do {
            stuck = shutdownThreads()
            if (stuck.isEmpty()) return
            Thread.sleep(20)
        } while (System.nanoTime() < deadline)
        check(stuck.isEmpty()) { "LSP client shutdown still blocked after fakeServer.stop(): $stuck" }
    }

    protected fun installFakeServer() {
        fakeServer.start()
        RtlumeLspIntegrationProvider.testDescriptorFactory = { project ->
            RtlumeLspClientDescriptor(project, "unused-in-fake-server-tests", LspCommunicationChannel.Socket(fakeServer.port, startProcess = false))
        }
    }

    private companion object {
        const val LSP_CLIENT_IMPL = "com.intellij.platform.lsp.impl.LspClientImpl"
        const val SHUTDOWN_AND_EXIT = "shutdownAndExit"
    }
}
