package dev.rtlume.lsp

import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.util.Disposer
import com.intellij.platform.lsp.api.customization.LspCallHierarchyDisabled
import com.intellij.platform.lsp.api.customization.LspCodeLensSupport
import com.intellij.platform.lsp.api.customization.LspDocumentHighlightsSupport
import com.intellij.platform.lsp.api.customization.LspFormattingCustomizer
import com.intellij.platform.lsp.api.customization.LspFormattingDisabled
import com.intellij.platform.lsp.api.customization.LspRenameSupport
import dev.rtlume.RtlumePlatformTestCase
import org.eclipse.lsp4j.CodeLens
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

/**
 * Compile-level / construction-level evidence for M0 checklist items that
 * don't require a running slang-server process (see RtlumeLspIntegrationTest
 * for the process-level checks).
 */
class RtlumeLspClientDescriptorTest : RtlumePlatformTestCase() {

    fun testSupportsSystemVerilogAndVerilogExtensions() {
        val svFile = myFixture.configureByText("top.sv", "module top; endmodule").virtualFile
        val vFile = myFixture.configureByText("top.v", "module top; endmodule").virtualFile
        val txtFile = myFixture.configureByText("notes.txt", "not verilog").virtualFile

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        assertTrue(descriptor.isSupportedFile(svFile))
        assertTrue(descriptor.isSupportedFile(vFile))
        assertFalse(descriptor.isSupportedFile(txtFile))
    }

    fun testCommandLineUsesConfiguredServerPath() {
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val commandLine = descriptor.createCommandLine()
        assertEquals("slang-server", commandLine.exePath)
    }

    fun testNoDarkfieldMeansNoParametersAndSlangDisplayName() {
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        assertTrue(descriptor.createCommandLine().parametersList.list.isEmpty())
        assertEquals("RTLume (slang-server)", descriptor.presentableName)
    }

    fun testDarkfieldCommandLineWithoutUvm() {
        val plain = RtlumeLspClientDescriptor(project, "/opt/slang-server").createCommandLine()
        val descriptor = RtlumeLspClientDescriptor(
            project,
            "/opt/slang-server",
            darkfield = RtlumeDarkfieldPathResolver.Resolution.Found("/opt/darkfield-lsp", null),
        )
        val commandLine = descriptor.createCommandLine()
        assertNotNull(plain.workDirectory)
        assertEquals("/opt/darkfield-lsp", commandLine.exePath)
        assertEquals(listOf("--slang-server", "/opt/slang-server"), commandLine.parametersList.list)
        assertEquals(plain.workDirectory, commandLine.workDirectory)
    }

    fun testDarkfieldCommandLineWithUvm() {
        val plain = RtlumeLspClientDescriptor(project, "/opt/slang-server").createCommandLine()
        val descriptor = RtlumeLspClientDescriptor(
            project,
            "/opt/slang-server",
            darkfield = RtlumeDarkfieldPathResolver.Resolution.Found("/opt/darkfield-lsp", "/opt/uvm/src"),
        )
        val commandLine = descriptor.createCommandLine()
        assertNotNull(plain.workDirectory)
        assertEquals("/opt/darkfield-lsp", commandLine.exePath)
        assertEquals(
            listOf("--slang-server", "/opt/slang-server", "--uvm-src", "/opt/uvm/src"),
            commandLine.parametersList.list,
        )
        assertEquals(plain.workDirectory, commandLine.workDirectory)
    }

    fun testDarkfieldDisplayName() {
        val descriptor = RtlumeLspClientDescriptor(
            project,
            "/opt/slang-server",
            darkfield = RtlumeDarkfieldPathResolver.Resolution.Found("/opt/darkfield-lsp", null),
        )
        assertEquals("RTLume (darkfield-lsp)", descriptor.presentableName)
    }

    /**
     * M0 checklist item 4: individual LSP features can be turned off via
     * LspCustomization. We disable formatting because verible-verilog-format
     * owns it (PLAN.md §2), not slang-server.
     */
    fun testFormattingIsDisabledInFavorOfVerible() {
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val customizer: LspFormattingCustomizer = descriptor.lspCustomization.formattingCustomizer
        assertSame(LspFormattingDisabled, customizer)
    }

    /**
     * PLAN.md §4 M2 spec 3: rename is opt-in per-language by default
     * ([LspRenameSupport.shouldRunRename] only returns true for TEXT/textmate),
     * so RTLume files must explicitly opt in.
     */
    fun testShouldRunRenameIsTrueForRtlumeFilesOnly() {
        val svFile = myFixture.configureByText("top.sv", "module top; endmodule")
        val vFile = myFixture.configureByText("top.v", "module top; endmodule")
        val txtFile = myFixture.configureByText("notes.txt", "not verilog")

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val renameCustomizer = descriptor.lspCustomization.renameCustomizer as LspRenameSupport
        assertTrue(renameCustomizer.shouldRunRename(svFile))
        assertTrue(renameCustomizer.shouldRunRename(vFile))
        assertFalse(renameCustomizer.shouldRunRename(txtFile))
    }

    /**
     * PLAN.md §4 M2 spec 3: only IDENTIFIER/ESCAPED_IDENTIFIER tokens are
     * renameable - keywords, macros, system tasks, comments, strings must
     * all return null. This is also the fallback range slang-server v0.3.0
     * actually uses, since it doesn't support `textDocument/prepareRename`
     * (PLAN.md §4 M2 開工前偵察).
     */
    fun testGetRenameableRangeAtOffsetOnlyAcceptsIdentifiers() {
        val svFile = myFixture.configureByText("top.sv", "module top;\n  wire foo;\nendmodule\n")
        val document = com.intellij.psi.PsiDocumentManager.getInstance(project).getDocument(svFile)!!

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val renameCustomizer = descriptor.lspCustomization.renameCustomizer as LspRenameSupport

        val identifierOffset = svFile.text.indexOf("foo") + 1
        val identifierRange = renameCustomizer.getRenameableRangeAtOffset(document, identifierOffset)
        assertEquals(com.intellij.openapi.util.TextRange(svFile.text.indexOf("foo"), svFile.text.indexOf("foo") + 3), identifierRange)

        val keywordOffset = svFile.text.indexOf("module") + 1
        assertNull(renameCustomizer.getRenameableRangeAtOffset(document, keywordOffset))
    }

    /**
     * PLAN.md §4 M2 spec 4: `.vh`/`.svh` diagnostics are dropped entirely
     * (no compilation context, all false positives - PLAN.md §4 M2 開工前偵察);
     * other RTLume files use the platform default (always ask).
     */
    fun testShouldAskServerForDiagnosticsIsFalseOnlyForHeaderFiles() {
        val svFile = myFixture.configureByText("top.sv", "module top; endmodule").virtualFile
        val svhFile = myFixture.configureByText("top.svh", "module top; endmodule").virtualFile
        val vhFile = myFixture.configureByText("top.vh", "module top; endmodule").virtualFile

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val diagnosticsCustomizer = descriptor.lspCustomization.diagnosticsCustomizer as com.intellij.platform.lsp.api.customization.LspDiagnosticsSupport
        assertTrue(diagnosticsCustomizer.shouldAskServerForDiagnostics(svFile))
        assertFalse(diagnosticsCustomizer.shouldAskServerForDiagnostics(svhFile))
        assertFalse(diagnosticsCustomizer.shouldAskServerForDiagnostics(vhFile))
    }

    /**
     * PLAN.md M13-5a: the platform default of `shouldAskServerForDocumentHighlights` is true
     * only for TEXT/textmate files, so RTLume files must opt in and others must not.
     */
    fun testShouldAskServerForDocumentHighlightsIsTrueForRtlumeFilesOnly() {
        val svFile = myFixture.configureByText("top.sv", "module top; endmodule")
        val vFile = myFixture.configureByText("top.v", "module top; endmodule")
        val txtFile = myFixture.configureByText("notes.txt", "not verilog")
        val pyFile = myFixture.configureByText("script.py", "x = 1\n")

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val customizer = descriptor.lspCustomization.documentHighlightsCustomizer as LspDocumentHighlightsSupport
        assertTrue(customizer.shouldAskServerForDocumentHighlights(svFile))
        assertTrue(customizer.shouldAskServerForDocumentHighlights(vFile))
        assertFalse(customizer.shouldAskServerForDocumentHighlights(pyFile))
        assertFalse(customizer.shouldAskServerForDocumentHighlights(txtFile))
    }

    /**
     * PLAN.md M13-6: only the "Go to Instantiation" lens (`slang.activateInstance`) is
     * displayed; `slang.showInHierarchy` and `slang.quickPick` are VS Code-side commands.
     */
    fun testCodeLensOnlyDisplaysGoToInstantiation() {
        val svFile = myFixture.configureByText("top.sv", "module top; endmodule").virtualFile
        val vFile = myFixture.configureByText("top.v", "module top; endmodule").virtualFile

        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        val customizer = descriptor.lspCustomization.codeLensCustomizer as LspCodeLensSupport
        val range = Range(Position(0, 7), Position(0, 10))
        fun lens(command: String?) = CodeLens(range, command?.let { Command("title", it) }, null)
        for (file in listOf(svFile, vFile)) {
            assertTrue(customizer.shouldAskServerForCodeLenses(file))
            assertTrue(customizer.shouldDisplayCodeLens(file, lens("slang.activateInstance")))
            assertFalse(customizer.shouldDisplayCodeLens(file, lens("slang.showInHierarchy")))
            assertFalse(customizer.shouldDisplayCodeLens(file, lens("slang.quickPick")))
            assertFalse(customizer.shouldDisplayCodeLens(file, lens(null)))
        }
    }

    /** PLAN.md M13-6: slang-server's callHierarchy is signal driver tracing, so it is turned off. */
    fun testCallHierarchyIsDisabled() {
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")
        assertSame(LspCallHierarchyDisabled, descriptor.lspCustomization.callHierarchyCustomizer)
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
     * PLAN.md §4 M2: shutdown-unexpectedly dedup lives on the descriptor
     * instance itself ([RtlumeLspClientDescriptor.lspServerListener]'s KDoc),
     * not on a project-wide reason, so repeated calls on the *same* instance
     * dedup - see [testNewDescriptorInstanceNotifiesAgainWithoutEverInitializing]
     * for the companion "different instance" case.
     */
    fun testShutdownUnexpectedlyDedupIsPerDescriptorInstance() {
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")

        val notifications = collectNotifications {
            descriptor.lspServerListener.serverStopped(false)
            descriptor.lspServerListener.serverStopped(false)
        }

        assertEquals("repeated calls on the same descriptor instance must dedup", 1, notifications.size)
    }

    /**
     * A *different* instance (what a restart actually creates - see
     * [RtlumeLspIntegrationProvider.fileOpened]) starts with its own,
     * untouched dedup state and notifies again - even though
     * `serverInitialized` was never called on either instance, i.e. even a
     * restart that never successfully initializes still notifies each time.
     */
    fun testNewDescriptorInstanceNotifiesAgainWithoutEverInitializing() {
        val firstAttempt = RtlumeLspClientDescriptor(project, "slang-server")
        val secondAttempt = RtlumeLspClientDescriptor(project, "slang-server")

        val notifications = collectNotifications {
            firstAttempt.lspServerListener.serverStopped(false)
            secondAttempt.lspServerListener.serverStopped(false)
        }

        assertEquals("a fresh descriptor instance must notify again", 2, notifications.size)
    }

    /** Companion of the two tests above: a *normal* stop must never notify. */
    fun testShutdownNormallyDoesNotNotify() {
        val descriptor = RtlumeLspClientDescriptor(project, "slang-server")

        val notifications = collectNotifications {
            descriptor.lspServerListener.serverStopped(true)
        }

        assertTrue(notifications.isEmpty())
    }
}
