package dev.rtlume.lsp

import com.intellij.openapi.application.WriteAction
import com.intellij.platform.lsp.api.LspCommunicationChannel
import com.intellij.testFramework.LoggedErrorProcessor
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectSettings
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.eclipse.lsp4j.InitializeResult

/**
 * Deterministic guards for the `serverInitialized` lookup:
 *  - when the descriptor's client is not in `LspClientManager.getClients` the miss must be a
 *    WARN and no `setTopLevel`/`setBuildFile` may be sent;
 *  - the lookup must wait for the platform's write action (the `ReadAction` wrapper), because
 *    the platform registers the client in the same write action that starts it.
 * Neither reproduces the race itself.
 */
class RtlumeServerInitializedUnregisteredTest : RtlumeFakeServerLspTestCase() {

    private fun unregisteredDescriptor() =
        RtlumeLspClientDescriptor(project, "unused", LspCommunicationChannel.Socket(fakeServer.port, startProcess = false))

    private fun withWarnings(body: (CopyOnWriteArrayList<String>) -> Unit) {
        val warnings = CopyOnWriteArrayList<String>()
        LoggedErrorProcessor.executeWith<RuntimeException>(object : LoggedErrorProcessor() {
            override fun processWarn(category: String, message: String, t: Throwable?): Boolean {
                warnings.add(message)
                return super.processWarn(category, message, t)
            }
        }) { body(warnings) }
    }

    private companion object {
        val DESCRIPTOR: String = RtlumeLspClientDescriptor::class.java.name
    }

    private fun lookupParkedOnReadLock() = Thread.getAllStackTraces().values.any { frames ->
        frames.any { it.className == "com.intellij.openapi.application.ReadAction" && it.methodName == "computeBlocking" } &&
            frames.any { it.className == DESCRIPTOR || it.className.startsWith("$DESCRIPTOR$") }
    }

    private fun sawMiss(warnings: List<String>) = warnings.any { it.contains("not registered (or already stopped)") }

    fun testUnregisteredDescriptorWarnsAndSendsNothing() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val buildFile = File(psiFile.virtualFile.parent.path, "design.f").apply { writeText("top.sv\n") }
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.BUILD_FILE
        RtlumeProjectSettings.getInstance(project).buildFile = buildFile.absolutePath

        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)
        PlatformTestUtil.waitWithEventsDispatching(
            "expected the real client's own slang.setBuildFile to reach the fake server",
            { fakeServer.executeCommandRequests.any { it.command == "slang.setBuildFile" } },
            15,
        )
        fakeServer.executeCommandRequests.clear()

        withWarnings { warnings ->
            unregisteredDescriptor().lspServerListener.serverInitialized(InitializeResult())
            PlatformTestUtil.waitWithEventsDispatching(
                "expected a WARN about the unregistered client",
                { sawMiss(warnings) },
                10,
            )
        }
        // Documentation more than detection: a miss cannot reach a send because `client` is
        // nullable and the early return is needed for the smart cast; no mutation turns this red
        // on its own (race 修復第 2 輪冷讀 A).
        assertTrue(
            "unregistered descriptor must not send commands, got: ${fakeServer.executeCommandRequests.map { it.command }}",
            fakeServer.executeCommandRequests.isEmpty(),
        )
    }

    fun testLookupWaitsForWriteAction() {
        val descriptor = unregisteredDescriptor()
        withWarnings { warnings ->
            WriteAction.run<RuntimeException> {
                descriptor.lspServerListener.serverInitialized(InitializeResult())
                // Wait until the lookup task is provably parked inside ReadAction.computeBlocking,
                // so "no WARN yet" is checked against a task that reached the lookup, not one the
                // pool merely hasn't scheduled (race 修復第 3 輪冷讀 F1; replaces a time window).
                // "Inside computeBlocking" equals "not yet looked up" only because this test holds
                // the write lock, so the read lock cannot be granted.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (!lookupParkedOnReadLock()) {
                    assertFalse("lookup must not run while the write action is held", sawMiss(warnings))
                    assertTrue(
                        "lookup task never reached ReadAction.computeBlocking; if the product code switched to " +
                            "another read-action API, update lookupParkedOnReadLock()",
                        System.nanoTime() < deadline,
                    )
                    Thread.sleep(10)
                }
                assertFalse("lookup must not run while the write action is held", sawMiss(warnings))
            }
            PlatformTestUtil.waitWithEventsDispatching(
                "expected a WARN once the write action ended",
                { sawMiss(warnings) },
                10,
            )
        }
    }
}
