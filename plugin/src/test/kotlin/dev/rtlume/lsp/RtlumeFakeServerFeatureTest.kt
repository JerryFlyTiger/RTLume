package dev.rtlume.lsp

import com.intellij.codeInsight.navigation.actions.GotoDeclarationAction
import com.intellij.codeInsight.template.impl.TemplateManagerImpl
import com.intellij.find.actions.FindUsagesAction
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspCommunicationChannel
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.platform.lsp.util.getLsp4jPosition
import com.intellij.refactoring.actions.RenameElementAction
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.settings.RtlumeSettingsConfigurable
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceEdit

/**
 * PLAN.md §4 M2 spec 7's "假 server" scenarios: an in-process
 * [RtlumeFakeLspServer] stands in for slang-server, wired in through the
 * exact production [RtlumeLspIntegrationProvider.testDescriptorFactory]
 * seam (same [RtlumeLspClientDescriptor.lspCustomization] and
 * `isSupportedFile` as the real thing - see that class's KDoc). Find Usages
 * and Rename go through real user routing (action / rename handler), not
 * `myFixture.findUsages`/`renameElementAtCaret`, to prove the request
 * actually reaches the server rather than PSI search (PLAN.md §2).
 */
class RtlumeFakeServerFeatureTest : RtlumeHeavyLspTestCase() {

    private lateinit var fakeServer: RtlumeFakeLspServer

    override fun setUp() {
        super.setUp()
        fakeServer = RtlumeFakeLspServer()
    }

    override fun tearDown() {
        try {
            // Stop any still-running client *before* killing the fake
            // server, while it's still around to answer the graceful
            // `shutdown` RPC instantly - otherwise every test that ends with
            // a live client (most of them - only the crash tests don't) pays
            // the same ~10s `shutdownExitDisconnect` stall documented on
            // testCrashNotifiesImmediatelyWithoutOpeningAnotherFile, just in
            // tearDown instead of in the test body. Already-crashed clients
            // (state ShutdownUnexpectedly) are removed by this call without
            // any RPC - see LspClientManagerImpl.ensureServerStopped, whose
            // early return for an already-shutdown state happens after (not
            // before) it updates the tracked client list.
            LspClientManager.getInstance(project).stopClients(RtlumeLspIntegrationProvider::class.java)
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

    private fun installFakeServer() {
        fakeServer.start()
        RtlumeLspIntegrationProvider.testDescriptorFactory = { project ->
            RtlumeLspClientDescriptor(project, "unused-in-fake-server-tests", LspCommunicationChannel.Socket(fakeServer.port, startProcess = false))
        }
    }

    /**
     * Matches how the platform itself converts a [VirtualFile] to an LSP URI
     * ([com.intellij.platform.lsp.api.LspClientDescriptor.getFileUri], not overridden by [RtlumeLspClientDescriptor]
     * so it doesn't depend on which descriptor instance computes it).
     */
    private fun fileUri(file: VirtualFile): String = RtlumeLspClientDescriptor(project, "unused").getFileUri(file)

    fun testFindUsagesRoutesThroughRealActionToFakeServer() {
        val expectedLocationUri = "file:///fake/other.sv"
        fakeServer.referencesResponse = listOf(Location(expectedLocationUri, Range(Position(2, 0), Position(2, 3))))
        installFakeServer()

        val psiFile = myFixture.addFileToProject("top.sv", "module top;\n  wire foo;\nendmodule\n")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val offset = myFixture.editor.document.text.indexOf("foo") + 1
        myFixture.editor.caretModel.moveToOffset(offset)
        val expectedPosition = getLsp4jPosition(myFixture.editor.document, offset)

        myFixture.testAction(FindUsagesAction())

        PlatformTestUtil.waitWithEventsDispatching(
            "fake server never received textDocument/references",
            { fakeServer.referencesRequests.isNotEmpty() },
            20,
        )

        val request = fakeServer.referencesRequests.single()
        assertEquals(expectedPosition.line, request.position.line)
        assertEquals(expectedPosition.character, request.position.character)
    }

    fun testRenameOnIdentifierRoutesThroughRealHandlerToFakeServer() {
        fakeServer.renameResponse = WorkspaceEdit(
            mapOf(
                "file:///fake/top.sv" to listOf(TextEdit(Range(Position(1, 7), Position(1, 10)), "bar")),
            ),
        )
        installFakeServer()

        val psiFile = myFixture.addFileToProject("top.sv", "module top;\n  wire foo;\nendmodule\n")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val offset = myFixture.editor.document.text.indexOf("foo") + 1
        myFixture.editor.caretModel.moveToOffset(offset)

        TemplateManagerImpl.setTemplateTesting(project)
        myFixture.testAction(RenameElementAction())

        // slang-server v0.3.0 doesn't support textDocument/prepareRename
        // (PLAN.md §4 M2 開工前偵察), so LspRenameHandler falls back to a
        // word-range inline template immediately; typing the new name and
        // finishing the template is what actually sends textDocument/rename
        // (see LspRenameHandler.startInlineRename - the request only goes
        // out once the user commits a name).
        val templateState = TemplateManagerImpl.getTemplateState(myFixture.editor)
        assertNotNull("expected an inline rename template to be active", templateState)
        // Typed Enter (not TemplateState.gotoEnd) finishes the template through
        // the normal editor action path, matching platform's own
        // `LspRenameTest` ("rename applies workspace edit from server").
        myFixture.type("bar\n")

        PlatformTestUtil.waitWithEventsDispatching(
            "fake server never received textDocument/rename",
            { fakeServer.renameRequests.isNotEmpty() },
            20,
        )
        assertEquals(1, fakeServer.renameRequests.size)
    }

    /**
     * Rename must not even ask the server when the caret is on a keyword
     * (PLAN.md §4 M2 spec 3: `getRenameableRangeAtOffset` returns null for
     * anything that isn't an IDENTIFIER/ESCAPED_IDENTIFIER token).
     */
    fun testRenameOnKeywordDoesNotSendRequestToFakeServer() {
        installFakeServer()

        val psiFile = myFixture.addFileToProject("top.sv", "module top;\nendmodule\n")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        // Caret inside the "module" keyword.
        myFixture.editor.caretModel.moveToLogicalPosition(LogicalPosition(0, 2))

        TemplateManagerImpl.setTemplateTesting(project)
        myFixture.testAction(RenameElementAction())

        // As in testRenameOnIdentifierRoutesThroughRealHandlerToFakeServer,
        // textDocument/rename is only sent once an inline rename template is
        // finished by typing a name + Enter, so asserting on renameRequests
        // alone would pass no matter what getRenameableRangeAtOffset returns.
        // The template is the load-bearing check: LspRenameHandler starts one
        // exactly when getRenameableRangeAtOffset returns a range, and aborts
        // with no request when it returns null.
        assertNull(
            "keyword must not start an inline rename template",
            TemplateManagerImpl.getTemplateState(myFixture.editor),
        )
        // No good positive event to wait on (nothing should happen); pump
        // events briefly so an incorrect async rename request would have
        // time to arrive, then assert it didn't.
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        Thread.sleep(500)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertTrue("rename must not be sent to the server for a keyword", fakeServer.renameRequests.isEmpty())
    }

    fun testDiagnosticsAreFilteredForHeaderFilesButNotForSourceFiles() {
        val diagnostic = Diagnostic(Range(Position(0, 0), Position(0, 5)), "fake diagnostic", DiagnosticSeverity.Error, "fake")

        installFakeServer()

        val svFile = myFixture.addFileToProject("design.sv", "module top;\nendmodule\n")
        val svhFile = myFixture.addFileToProject("design.svh", "module top;\nendmodule\n")
        fakeServer.diagnosticsByUri = mapOf(
            fileUri(svFile.virtualFile) to listOf(diagnostic),
            fileUri(svhFile.virtualFile) to listOf(diagnostic),
        )

        myFixture.configureFromExistingVirtualFile(svFile.virtualFile)
        openFileAndWaitForLspClient(svFile.virtualFile)
        assertDiagnosticEventuallyHighlighted(svFile.virtualFile, shouldBeHighlighted = true)

        myFixture.configureFromExistingVirtualFile(svhFile.virtualFile)
        openFileAndWaitForLspClient(svhFile.virtualFile)
        assertDiagnosticEventuallyHighlighted(svhFile.virtualFile, shouldBeHighlighted = false)
    }

    private fun assertDiagnosticEventuallyHighlighted(file: VirtualFile, shouldBeHighlighted: Boolean) {
        myFixture.configureFromExistingVirtualFile(file)
        var highlights = myFixture.doHighlighting()
        fun hasFakeDiagnostic() = highlights.any { it.description == "fake diagnostic" && it.severity == HighlightSeverity.ERROR }

        if (shouldBeHighlighted && !hasFakeDiagnostic()) {
            PlatformTestUtil.waitWithEventsDispatching(
                "expected fake diagnostic to show up as a highlight for ${file.name}",
                {
                    highlights = myFixture.doHighlighting()
                    hasFakeDiagnostic()
                },
                10,
            )
        } else if (!shouldBeHighlighted) {
            // No positive event to wait on; pump events so an incorrectly-shown
            // annotation would have time to appear, then assert it didn't.
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(500)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            highlights = myFixture.doHighlighting()
        }
        assertEquals(shouldBeHighlighted, hasFakeDiagnostic())
    }

    fun testGoToDefinitionNavigatesToFakeServerLocation() {
        val targetFile = myFixture.addFileToProject("target.sv", "module target;\nendmodule\n")
        fakeServer.definitionResponse = listOf(Location(fileUri(targetFile.virtualFile), Range(Position(0, 7), Position(0, 13))))
        installFakeServer()

        val psiFile = myFixture.addFileToProject("top.sv", "module top;\n  target inst();\nendmodule\n")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val offset = myFixture.editor.document.text.indexOf("target", myFixture.editor.document.text.indexOf("module top"))
            .let { myFixture.editor.document.text.indexOf("target", it + 1) }
        myFixture.editor.caretModel.moveToOffset(offset + 1)

        // Uses the real AnAction (not performEditorAction("GotoDeclaration")):
        // LspImplicitReferenceProvider only sends textDocument/definition when
        // CurrentActionHolder.currentActionClass is GotoDeclarationAction,
        // which an AnActionListener sets while the action system runs the
        // action - performEditorAction doesn't go through that pipeline.
        myFixture.testAction(GotoDeclarationAction())

        PlatformTestUtil.waitWithEventsDispatching(
            "fake server never received textDocument/definition",
            { fakeServer.definitionRequests.isNotEmpty() },
            20,
        )
        PlatformTestUtil.waitWithEventsDispatching(
            "editor did not navigate to the fake server's declared definition",
            { FileEditorManager.getInstance(project).selectedFiles.contains(targetFile.virtualFile) },
            20,
        )
    }

    /**
     * PLAN.md §4 M2 spec 2 covers "can't start at all"; this covers the
     * companion case - an already-running client that dies later - now
     * pushed immediately via [RtlumeLspClientDescriptor.lspServerListener]
     * instead of being discovered on the next [RtlumeLspIntegrationProvider.fileOpened].
     *
     * This is "immediate" only in the sense that no second file needs to be
     * opened - it still measurably takes ~10s in practice. Closing the fake
     * server's socket makes the platform's own reader thread see EOF and
     * call `handleMaybeUnexpectedServerStop` (`Lsp4jServerConnector.kt:92`),
     * but `Lsp4jServerConnectorSocket.isConnectionAlive()` (`Lsp4jServerConnectorSocket.kt:90-95`)
     * only checks the *client's own* `socket.isClosed`, which nothing sets
     * when the *remote* end closes - unlike the stdio channel, which checks
     * `processHandler.isProcessTerminated` (`Lsp4jServerConnectorStdio.kt:31`)
     * and correctly notices a dead process. So `shutdownExitDisconnect`
     * (`Lsp4jServerConnector.kt:130-134`) still believes the connection is
     * alive, sends a `shutdown` request into the void, and blocks on its
     * hardcoded 10-second `future.get` before giving up and finally calling
     * [RtlumeLspClientDescriptor.lspServerListener]'s `serverStopped`. This
     * is a quirk of this test's socket-based fake-server rig (production
     * always uses stdio - see [RtlumeLspClientDescriptor]'s class KDoc), so
     * nothing in production code needs to change for it. The stall is not a
     * law of nature either: a rig that answered `shutdown` before going away,
     * or closed with `SO_LINGER = 0` so the client's socket errors out, would
     * likely avoid it. Neither was tried - the two tests that pay this cost
     * are bounded and the rest of the class no longer pays it (tearDown stops
     * the client before killing the server), so it wasn't worth the risk of a
     * subtler rig.
     */
    fun testCrashNotifiesImmediatelyWithoutOpeningAnotherFile() {
        installFakeServer()
        val psiFile = myFixture.addFileToProject("crash.sv", "module top; endmodule\n")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val notifications = mutableListOf<Notification>()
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

            // No further file is opened anywhere in this test - the
            // notification must arrive from the crash push alone.
            PlatformTestUtil.waitWithEventsDispatching(
                "expected a shutdown-unexpectedly notification once the fake server's socket closed, without opening another file",
                { notifications.isNotEmpty() },
                20,
            )
        } finally {
            Disposer.dispose(disposable)
        }
        assertEquals(1, notifications.size)
        // Content, not just count: notifyServerNotFound uses a different dedup
        // reason, so a wrong call here would also yield exactly one notification.
        assertTrue(notifications.single().content.contains("stopped unexpectedly"))
        assertTrue(
            "expected a 'Configure…' action to open RTLume settings",
            notifications.single().actions.any { it.templateText == "Configure…" },
        )
    }

    /**
     * Companion of [testCrashNotifiesImmediatelyWithoutOpeningAnotherFile]:
     * a crash-restart-crash sequence must notify again on the second crash,
     * not just the first ever (PLAN.md §4 M2: restarting builds a brand-new
     * [RtlumeLspClientDescriptor] instance, with its own untouched
     * dedup - see that class's `lspServerListener` KDoc).
     */
    fun testRepeatedCrashNotifiesEachTime() {
        installFakeServer()
        val psiFile = myFixture.addFileToProject("repeat.sv", "module top; endmodule\n")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val notifications = mutableListOf<Notification>()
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
                "expected a notification after the first crash",
                { notifications.size >= 1 },
                20,
            )
            assertEquals(1, notifications.size)

            // Fresh fake server instance + a fresh connection to accept the
            // restarted client - the original accept() already completed for
            // the first client, same as testSettingsApplyRestartsRunningClient.
            fakeServer = RtlumeFakeLspServer()
            installFakeServer()
            LspClientManager.getInstance(project).stopAndRestartClientsIfNeeded(RtlumeLspIntegrationProvider::class.java)
            PlatformTestUtil.waitWithEventsDispatching(
                "expected the restarted RTLume LSP client to reach Running",
                {
                    LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)
                        .any { it.state == LspServerState.Running }
                },
                20,
            )

            fakeServer.stop()
            PlatformTestUtil.waitWithEventsDispatching(
                "expected a second notification after the second crash",
                { notifications.size >= 2 },
                20,
            )
        } finally {
            Disposer.dispose(disposable)
        }
        assertEquals(2, notifications.size)
        assertTrue(notifications.all { it.content.contains("stopped unexpectedly") })
    }

    /**
     * Companion of the two crash tests above: neither the project-close path
     * nor the widget's Stop/Restart (both funnel through
     * [LspClientManager.stopClients]/[LspClientManager.stopAndRestartClientsIfNeeded])
     * may notify shutdown-unexpectedly, since `lspServerListener.serverStopped`
     * is called with `shutdownNormally = true` for both.
     */
    fun testStopAndRestartClientsIfNeededDoesNotNotify() {
        installFakeServer()
        val psiFile = myFixture.addFileToProject("restart.sv", "module top; endmodule\n")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)
        val originalClient = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        // One fake server instance serves every connection, so its exit count
        // is cumulative: baseline it here instead of waiting for an absolute
        // value that a later connection could also satisfy.
        val exitsBeforeRestart = fakeServer.exitRequests.get()

        // Fresh connection to accept the restarted client, same reasoning as
        // testSettingsApplyRestartsRunningClient.
        fakeServer.start()

        val notifications = mutableListOf<Notification>()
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

            LspClientManager.getInstance(project).stopAndRestartClientsIfNeeded(RtlumeLspIntegrationProvider::class.java)

            PlatformTestUtil.waitWithEventsDispatching(
                "expected a new RTLume LSP client (not the original instance) to reach Running after stopAndRestartClientsIfNeeded",
                {
                    LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)
                        .any { it !== originalClient && it.state == LspServerState.Running }
                },
                20,
            )
            // The original client is removed from LspClientManager's tracked
            // list synchronously (LspClientManagerImpl.handleServerStop),
            // before its background graceful shutdown/exit sequence over the
            // old (still-alive) connection actually runs - waiting only for
            // the above would let that background thread finish after this
            // test method returns, leaking into the next test's thread-leak
            // check (this is exactly what the review flagged: only the NEW
            // client's Running state was awaited, not the old client's stop).
            // fakeServer.exit() firing is the old connection's graceful
            // shutdown actually completing.
            PlatformTestUtil.waitWithEventsDispatching(
                "expected the original client to be gone from LspClientManager after the restart",
                {
                    LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)
                        .none { it === originalClient }
                },
                20,
            )
            PlatformTestUtil.waitWithEventsDispatching(
                "expected the original client's graceful shutdown (fake server exit notification) to finish",
                { fakeServer.exitRequests.get() >= exitsBeforeRestart + 1 },
                20,
            )
            // No good positive event to wait on for "no notification arrived";
            // pump events so an incorrect one would have time to show up.
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(500)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        } finally {
            Disposer.dispose(disposable)
        }
        assertTrue(
            "an intentional restart must not notify shutdown-unexpectedly, got: ${notifications.map { it.content }}",
            notifications.isEmpty(),
        )
    }

    fun testStopClientsDoesNotNotify() {
        installFakeServer()
        val psiFile = myFixture.addFileToProject("stop.sv", "module top; endmodule\n")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val notifications = mutableListOf<Notification>()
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

            LspClientManager.getInstance(project).stopClients(RtlumeLspIntegrationProvider::class.java)

            PlatformTestUtil.waitWithEventsDispatching(
                "expected the RTLume LSP client to actually stop after stopClients",
                { LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).isEmpty() },
                20,
            )
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(500)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        } finally {
            Disposer.dispose(disposable)
        }
        assertTrue(
            "an intentional stop must not notify shutdown-unexpectedly, got: ${notifications.map { it.content }}",
            notifications.isEmpty(),
        )
    }

    /**
     * PLAN.md §4 M2 spec 1: Apply must restart already-running clients
     * without an IDE restart. Proven end-to-end through the fake server: a
     * second `textDocument/initialize` only arrives if the platform actually
     * tore down and restarted the client.
     */
    fun testSettingsApplyRestartsRunningClient() {
        installFakeServer()

        val psiFile = myFixture.addFileToProject("apply.sv", "module top; endmodule\n")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        PlatformTestUtil.waitWithEventsDispatching(
            "fake server never received the first textDocument/initialize",
            { fakeServer.initializeRequests.get() >= 1 },
            10,
        )

        // The restarted client needs a fresh connection to accept - the
        // original accept() already completed for the first client above.
        val exitsBeforeApply = fakeServer.exitRequests.get()
        fakeServer.start()

        val configurable = RtlumeSettingsConfigurable()
        configurable.createComponent()
        try {
            configurable.apply()

            PlatformTestUtil.waitWithEventsDispatching(
                "Apply did not restart the client (no second textDocument/initialize)",
                { fakeServer.initializeRequests.get() >= 2 },
                20,
            )
            // Same reasoning as testStopAndRestartClientsIfNeededDoesNotNotify:
            // Apply's stopAndRestartClientsIfNeeded also stops the original
            // (still-alive) client in the background - wait for its graceful
            // shutdown to actually finish so it doesn't leak past this test.
            PlatformTestUtil.waitWithEventsDispatching(
                "expected the original client's graceful shutdown (fake server exit notification) to finish",
                { fakeServer.exitRequests.get() >= exitsBeforeApply + 1 },
                20,
            )
        } finally {
            configurable.disposeUIResources()
        }
    }
}
