package dev.rtlume.trace

import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.RtlumeFakeServerLspTestCase
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.util.concurrent.TimeUnit

/**
 * PLAN.md M15b-1: [RtlumeSignalTrace.runningClient] / the [com.intellij.openapi.project.Project] overload against the fake server.
 *
 * The non-Running test waits for the "stopped unexpectedly" notification after `stop()`: the platform's LSP listener
 * pooled thread stays blocked for about 10 s (`shutdownExitDisconnect`), and finishing inside the test keeps that
 * from tripping `ThreadLeakTracker` in tearDown.
 */
class RtlumeSignalTraceFakeServerTest : RtlumeFakeServerLspTestCase() {

    private val topText = "module top;\n  logic w;\nendmodule\n"

    private fun clients() = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)

    private fun trace(file: VirtualFile, direction: RtlumeSignalTraceDirection = RtlumeSignalTraceDirection.DRIVERS): RtlumeSignalTraceResult {
        val document = FileDocumentManager.getInstance().getDocument(file)!!
        val offset = topText.indexOf("logic w;") + "logic ".length
        return ApplicationManager.getApplication().executeOnPooledThread<RtlumeSignalTraceResult> {
            RtlumeSignalTrace.trace(project, file, document, offset, direction)
        }.get(40, TimeUnit.SECONDS)
    }

    private fun instanceRequests() = fakeServer.executeCommandRequests.count { it.command == "slang.getInstances" }

    fun testNoClientReturnsNoServer() {
        val file = myFixture.addFileToProject("top.sv", topText).virtualFile
        assertTrue("precondition: no client", clients().isEmpty())
        assertNull(RtlumeSignalTrace.runningClient(project))
        assertEquals(RtlumeSignalTraceResult.NoServer, trace(file))
    }

    fun testNonRunningClientReturnsNoServer() {
        installFakeServer()
        val psiFile = myFixture.addFileToProject("top.sv", topText)
        val file = psiFile.virtualFile
        fakeServer.executeCommandResponses = mapOf("slang.getInstances" to listOf("top.w"))
        myFixture.configureFromExistingVirtualFile(file)
        openFileAndWaitForLspClient(file)
        assertNotNull(RtlumeSignalTrace.runningClient(project))

        val notifications = java.util.concurrent.CopyOnWriteArrayList<Notification>()
        val disposable = Disposer.newDisposable()
        try {
            project.messageBus.connect(disposable).subscribe(
                Notifications.TOPIC,
                object : Notifications {
                    override fun notify(notification: Notification) {
                        notifications.add(notification)
                    }
                },
            )
            fakeServer.stop()
            PlatformTestUtil.waitWithEventsDispatching(
                "expected a shutdown-unexpectedly notification once the fake server's socket closed",
                { notifications.any { it.content.contains("stopped unexpectedly") } },
                20,
            )
        } finally {
            Disposer.dispose(disposable)
        }
        PlatformTestUtil.waitWithEventsDispatching(
            "expected a listed client that is not Running after the fake server stopped",
            { clients().isNotEmpty() && clients().none { it.state == LspServerState.Running } },
            30,
        )
        assertTrue("precondition: client still listed", clients().isNotEmpty())
        assertTrue("precondition: client not Running", clients().none { it.state == LspServerState.Running })

        assertNull(RtlumeSignalTrace.runningClient(project))
        assertEquals(RtlumeSignalTraceResult.NoServer, trace(file))
    }

    fun testRunningClientReachesServer() {
        installFakeServer()
        val file = myFixture.addFileToProject("top.sv", topText).virtualFile
        val locJson = mapOf(
            "path" to "top.w",
            "location" to mapOf(
                "uri" to "file:///top.sv",
                "range" to mapOf(
                    "start" to mapOf("line" to 1, "character" to 8),
                    "end" to mapOf("line" to 1, "character" to 9),
                ),
            ),
        )
        fakeServer.executeCommandResponses = mapOf(
            "slang.getInstances" to listOf("top.w"),
            "slang.getDriversWithLocation" to listOf(locJson),
        )
        myFixture.configureFromExistingVirtualFile(file)
        openFileAndWaitForLspClient(file)

        val result = trace(file)
        assertEquals(
            RtlumeSignalTraceResult.Found(
                listOf("top.w"),
                false,
                listOf(Location("file:///top.sv", Range(Position(1, 8), Position(1, 9)))),
            ),
            result,
        )
        assertEquals(1, instanceRequests())
    }
}
