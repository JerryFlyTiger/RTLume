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
import com.intellij.platform.lsp.api.LspClientDescriptor
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspCommunicationChannel
import com.intellij.platform.lsp.api.LspIntegrationProvider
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
            fakeServer.stop()
        } finally {
            super.tearDown()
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

    private fun collectNotifications(block: () -> Unit): List<Notification> {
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
            block()
        } finally {
            Disposer.dispose(disposable)
        }
        return notifications
    }

    /**
     * PLAN.md §4 M2 spec 2 covers "can't start at all"; this covers the
     * companion case of [RtlumeLspIntegrationProvider.notifyIfAnyClientShutDownUnexpectedly]
     * - an already-running client that dies later must also surface a
     * notification, checked again on the next [RtlumeLspIntegrationProvider.fileOpened].
     *
     * Tried a fake server that accepts the socket and closes it right away
     * first: it does drive the client to
     * ShutdownUnexpectedly, but the platform's own
     * `LspClientImpl.shutdownAndExit` then tries to send a shutdown request
     * over the already-dead socket and blocks, which the test framework's
     * thread-leak check flags as a real thread leak at tearDown. A
     * nonexistent server executable avoids that: no socket/process is ever
     * actually established, so there is nothing for shutdownAndExit to hang
     * on.
     */
    fun testFileOpenedNotifiesWhenAnExistingClientShutDownUnexpectedly() {
        val nonexistentServerPath = java.io.File(myFixture.tempDirFixture.tempDirPath, "does-not-exist").absolutePath
        RtlumeLspIntegrationProvider.testDescriptorFactory = { project -> RtlumeLspClientDescriptor(project, nonexistentServerPath) }

        val firstFile = myFixture.addFileToProject("crash1.sv", "module top; endmodule\n").virtualFile
        FileEditorManager.getInstance(project).openFile(firstFile, true)

        PlatformTestUtil.waitWithEventsDispatching(
            "expected the RTLume LSP client to reach ShutdownUnexpectedly for a nonexistent server executable",
            {
                LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)
                    .any { it.state == LspServerState.ShutdownUnexpectedly }
            },
            20,
        )

        // A second RTLume file, opened directly through fileOpened (not via
        // the editor) so the manual call below is the only one observed -
        // same reasoning as RtlumeLspNotificationTest's
        // testFileOpenedDoesNotStartClientWhenConfiguredServerPathIsInvalid.
        val secondFile = myFixture.addFileToProject("crash2.sv", "module top2; endmodule\n").virtualFile
        val notifications = collectNotifications {
            RtlumeLspIntegrationProvider().fileOpened(
                project,
                secondFile,
                object : LspIntegrationProvider.LspClientStarter {
                    override fun ensureClientStarted(descriptor: LspClientDescriptor) = Unit
                },
            )
        }
        assertEquals(1, notifications.size)
        // Content, not just count: notifyServerNotFound uses a different dedup
        // reason, so a wrong call here would also yield exactly one notification.
        assertTrue(notifications.single().content.contains("stopped unexpectedly"))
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
        } finally {
            configurable.disposeUIResources()
        }
    }
}
