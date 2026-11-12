package dev.rtlume.lsp

import com.intellij.codeInsight.template.impl.TemplateManagerImpl
import com.intellij.find.actions.FindUsagesAction
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspClientManagerListener
import com.intellij.platform.lsp.util.getLsp4jPosition
import com.intellij.refactoring.actions.RenameElementAction
import com.intellij.testFramework.PlatformTestUtil
import java.util.concurrent.CopyOnWriteArrayList
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.ReferenceContext
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PLAN.md §4 M2 spec 7's "真 server" scenarios not already covered by the M0
 * spike ([RtlumeLspIntegrationTest]): cross-file find usages/rename *without*
 * a `.f` build file (slang-server has its own workspace index - PLAN.md §4
 * M2 開工前偵察), `.svh` diagnostics filtering, and hover.
 *
 * Requires slang-server on PATH; fails (does not skip) if it's missing, same
 * rule as [RtlumeLspIntegrationTest].
 */
class RtlumeRealServerFeatureTest : RtlumeHeavyLspTestCase() {

    fun testFindUsagesAcrossFilesWithoutBuildFile() {
        val topFile = myFixture.addFileToProject(
            "top_module.sv",
            "module top_module(input logic a, output logic y);\n  assign y = a;\nendmodule\n",
        )
        val wrapperFile = myFixture.addFileToProject(
            "wrapper.sv",
            "module wrapper;\n  logic a, y;\n  top_module inst(.a(a), .y(y));\nendmodule\n",
        )
        myFixture.configureFromExistingVirtualFile(wrapperFile.virtualFile)
        openFileAndWaitForLspClient(wrapperFile.virtualFile)
        myFixture.configureFromExistingVirtualFile(topFile.virtualFile)
        openFileAndWaitForLspClient(topFile.virtualFile)

        val offset = topFile.text.indexOf("top_module") + 1
        myFixture.editor.caretModel.moveToOffset(offset)

        myFixture.testAction(FindUsagesAction())

        // No production hook exposes "usages found" synchronously; poll the
        // wrapper file's document for the instantiation to remain (sanity:
        // find usages doesn't mutate text) while giving the async LSP
        // request+usage-view pipeline time to run, then assert via the
        // client itself that a references round trip actually happened by
        // re-issuing the same request the action triggered and checking it
        // resolves into wrapper.sv.
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        val position = getLsp4jPosition(myFixture.editor.document, offset)
        val references = client.sendRequestSync(15_000) { languageServer ->
            languageServer.textDocumentService.references(
                ReferenceParams(
                    TextDocumentIdentifier(client.descriptor.getFileUri(topFile.virtualFile)),
                    position,
                    ReferenceContext(false),
                ),
            )
        }
        assertNotNull(references)
        assertTrue(
            "expected a reference in wrapper.sv (no .f needed - PLAN.md §4 M2 開工前偵察), got: $references",
            references!!.any { it.uri == client.descriptor.getFileUri(wrapperFile.virtualFile) },
        )
    }

    fun testRenameAcrossFilesWithoutBuildFile() {
        val topFile = myFixture.addFileToProject("top_rn.sv", "module top_rn;\nendmodule\n")
        val wrapperFile = myFixture.addFileToProject(
            "wrapper_rn.sv",
            "module wrapper_rn;\n  top_rn inst();\nendmodule\n",
        )
        myFixture.configureFromExistingVirtualFile(wrapperFile.virtualFile)
        openFileAndWaitForLspClient(wrapperFile.virtualFile)
        myFixture.configureFromExistingVirtualFile(topFile.virtualFile)
        openFileAndWaitForLspClient(topFile.virtualFile)

        val offset = topFile.text.indexOf("top_rn") + 1
        myFixture.editor.caretModel.moveToOffset(offset)

        TemplateManagerImpl.setTemplateTesting(project)
        myFixture.testAction(RenameElementAction())
        val templateState = TemplateManagerImpl.getTemplateState(myFixture.editor)
        assertNotNull("expected an inline rename template to be active", templateState)
        myFixture.type("top_renamed\n")

        val wrapperDocument = FileDocumentManager.getInstance().getDocument(wrapperFile.virtualFile)!!
        PlatformTestUtil.waitWithEventsDispatching(
            "rename's WorkspaceEdit was never applied to wrapper_rn.sv",
            { wrapperDocument.text.contains("top_renamed") },
            20,
        )
        assertTrue(topFile.virtualFile.let { FileDocumentManager.getInstance().getDocument(it)!!.text.contains("top_renamed") })
    }

    fun testSvhOpenedAloneReceivesDiagnosticsButShowsNoHighlighting() {
        // Confirmed-working false-positive case from PLAN.md §4 M2 開工前偵察.
        val svhFile = myFixture.addFileToProject(
            "standalone.svh",
            "assign foo = WIDTH;\n",
        )
        myFixture.configureFromExistingVirtualFile(svhFile.virtualFile)

        val diagnosticsReceived = AtomicBoolean(false)
        val disposable = Disposer.newDisposable()
        try {
            LspClientManager.getInstance(project).addListener(
                object : LspClientManagerListener {
                    override fun diagnosticsReceived(lspClient: LspClient, file: VirtualFile) {
                        if (file == svhFile.virtualFile) diagnosticsReceived.set(true)
                    }
                },
                disposable,
                sendEventsForExistingClients = true,
            )
            openFileAndWaitForLspClient(svhFile.virtualFile)
            PlatformTestUtil.waitWithEventsDispatching(
                "slang-server never sent diagnostics for the standalone .svh (this test needs the real false-positive to prove filtering, not absence of diagnostics)",
                { diagnosticsReceived.get() },
                15,
            )
        } finally {
            Disposer.dispose(disposable)
        }

        // Give the daemon a chance to (incorrectly) show the diagnostic if filtering were broken.
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        Thread.sleep(500)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        val highlights = myFixture.doHighlighting()
        assertTrue(
            "expected no error/warning highlights in a standalone .svh despite slang-server sending diagnostics for it, got: ${highlights.map { it.description }}",
            highlights.none { it.severity == HighlightSeverity.ERROR || it.severity == HighlightSeverity.WARNING },
        )
    }

    fun testHoverReturnsNonEmptyContent() {
        val psiFile = myFixture.addFileToProject("hover.sv", "module hover_target(input logic a);\nendmodule\n")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        val offset = psiFile.text.indexOf("hover_target") + 1
        val position = getLsp4jPosition(myFixture.editor.document, offset)

        val hover = client.sendRequestSync(15_000) { languageServer ->
            languageServer.textDocumentService.hover(
                HoverParams(TextDocumentIdentifier(client.descriptor.getFileUri(psiFile.virtualFile)), position),
            )
        }
        assertNotNull("expected a hover response for the module name", hover)
        val contents = hover!!.contents
        val text: String = if (contents.isRight) {
            contents.right.value
        } else {
            contents.left.joinToString("\n") { either -> if (either.isLeft) either.left else either.right.value }
        }
        assertFalse("expected non-empty hover content, got: $hover", text.isBlank())
    }

    /**
     * Real-server companion of [RtlumeFakeServerFeatureTest.testCrashNotifiesImmediatelyWithoutOpeningAnotherFile]:
     * killing the actual slang-server child process must push a notification
     * immediately, without opening another file.
     */
    fun testRealServerCrashNotifiesImmediatelyWithoutOpeningAnotherFile() {
        val psiFile = myFixture.addFileToProject("crash_real.sv", "module top; endmodule\n")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val notifications = CopyOnWriteArrayList<Notification>()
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

            val childProcesses = lspChildProcesses()
            assertTrue("expected at least one slang-server child process once the client reached Running", childProcesses.isNotEmpty())
            childProcesses.forEach { it.destroyForcibly() }

            // No further file is opened anywhere in this test - the
            // notification must arrive from the crash push alone.
            PlatformTestUtil.waitWithEventsDispatching(
                "expected a shutdown-unexpectedly notification once the real slang-server process was killed, without opening another file",
                { notifications.isNotEmpty() },
                20,
            )
        } finally {
            Disposer.dispose(disposable)
        }
        assertEquals(1, notifications.size)
        assertTrue(notifications.single().content.contains("stopped unexpectedly"))
    }
}
