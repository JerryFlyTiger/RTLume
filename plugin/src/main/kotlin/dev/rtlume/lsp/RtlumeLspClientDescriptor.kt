package dev.rtlume.lsp

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspCommunicationChannel
import com.intellij.platform.lsp.api.LspServerListener
import com.intellij.platform.lsp.api.ProjectWideLspClientDescriptor
import com.intellij.platform.lsp.api.customization.LspCustomization
import com.intellij.platform.lsp.api.customization.LspDiagnosticsSupport
import com.intellij.platform.lsp.api.customization.LspFormattingDisabled
import com.intellij.platform.lsp.api.customization.LspRenameSupport
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import dev.rtlume.lang.RtlumeTokenTypes
import dev.rtlume.lang.isRtlumeFile
import dev.rtlume.lang.isRtlumeFileType
import java.util.concurrent.atomic.AtomicBoolean
import org.eclipse.lsp4j.Diagnostic
import org.jetbrains.annotations.TestOnly

/**
 * Starts slang-server over stdio for the whole project.
 *
 * `serverPath` comes from [RtlumeServerPathResolver] (PLAN.md §4 M2 spec 1-2);
 * [RtlumeLspIntegrationProvider.fileOpened] resolves it and refuses to start
 * a client at all if resolution fails, rather than passing a bad path here.
 *
 * @param communicationChannel [TestOnly] seam: production code always uses the
 * default (stdio via [createCommandLine]). Tests inject a
 * [LspCommunicationChannel.Socket] with `startProcess = false` pointed at an
 * in-process fake lsp4j server, so [RtlumeLspIntegrationTest] and friends
 * exercise this exact class's [lspCustomization] and [isSupportedFile] -
 * see [RtlumeLspIntegrationProvider.testDescriptorFactory].
 */
class RtlumeLspClientDescriptor(
    project: Project,
    private val serverPath: String,
    private val communicationChannel: LspCommunicationChannel = LspCommunicationChannel.StdIO,
) : ProjectWideLspClientDescriptor(project, "RTLume (slang-server)") {

    override fun isSupportedFile(file: VirtualFile): Boolean = isRtlumeFile(file)

    override val lspCommunicationChannel: LspCommunicationChannel = communicationChannel

    /**
     * slang-server resolves relative paths in a `.f` build file (and config
     * discovery like `.slang/server.json`) against its own process working
     * directory, not against the `.f` file's directory or the LSP
     * workspace root URI (verified empirically: with a mismatched process
     * cwd, `slang.setBuildFile` fails with "'design.sv': No such file or
     * directory" even though the `.f` file itself and the referenced
     * `.sv` file are found fine). Without this, `createCommandLine()`
     * would inherit the IDE process's own cwd, which has nothing to do
     * with the project.
     */
    override fun createCommandLine(): GeneralCommandLine =
        GeneralCommandLine(serverPath).withWorkDirectory(roots.firstOrNull()?.path)

    /**
     * Pushes an immediate notification the moment the server dies (PLAN.md §4
     * M2 spec: notify as soon as it happens, never on an intentional stop) -
     * except while the *project itself* is disposed, which the platform can
     * legitimately trigger with `shutdownNormally = false`: closing a project
     * while a client is still initializing makes `LspClientImpl.connect`
     * catch its own `AlreadyDisposedException` and call
     * `ensureServerStopped(false)` (`LspClientImpl.kt:257-263`), i.e. an
     * *unexpected* shutdown on an *already-disposed* project. [notify]'s
     * disposed-project guard is what makes that safe here, not this class.
     *
     * Otherwise, [LspServerListener.serverStopped] is called with
     * `shutdownNormally = false` only for crashes/disconnects/initialize
     * failures, never for the project closing on a live client, settings
     * "Apply", or the widget's Restart/Stop (verified in
     * `Lsp4jServerConnector.shutdownExitDisconnect` and
     * `LspClientManagerImpl`'s explicit-stop paths).
     *
     * Dedup is per *instance* of this descriptor, not per project: every
     * restart (successful or not - `RtlumeLspIntegrationProvider.fileOpened`
     * runs again and constructs a brand-new [RtlumeLspClientDescriptor])
     * creates a fresh [hasNotifiedShutdownUnexpectedly], so a crash after a
     * restart notifies again regardless of whether the restarted attempt
     * ever reached [LspServerListener.serverInitialized].
     */
    private val hasNotifiedShutdownUnexpectedly = AtomicBoolean(false)

    override val lspServerListener: LspServerListener = object : LspServerListener {
        override fun serverStopped(shutdownNormally: Boolean) {
            if (!shutdownNormally && hasNotifiedShutdownUnexpectedly.compareAndSet(false, true)) {
                RtlumeLspNotifications.notifyServerShutdownUnexpectedly(project)
            }
        }
    }

    override val lspCustomization: LspCustomization = RtlumeLspCustomization()

    // Inner (not nested) class: the rename customizer below needs `project`
    // to resolve the PsiFile for the document it's given.
    private inner class RtlumeLspCustomization : LspCustomization() {
        /**
         * Formatting stays owned by verible-verilog-format (PLAN.md §2 功能歸屬表:
         * slang-server has no formatter yet, and we want exactly one formatter
         * wired in even after it grows one).
         */
        override val formattingCustomizer = LspFormattingDisabled

        /**
         * Rename is opt-in per-language by default (PLAN.md §4 M2 開工前偵察:
         * `LspRenameSupport.shouldRunRename` only returns true for TEXT/textmate).
         * `getRenameableRangeAtOffset` is also the fallback used when the server
         * doesn't support `textDocument/prepareRename` - true for slang-server
         * v0.3.0 - so it's load-bearing here, not just a safety net (spec 3).
         */
        override val renameCustomizer = object : LspRenameSupport() {
            override fun shouldRunRename(psiFile: PsiFile): Boolean = isRtlumeFileType(psiFile.fileType)

            override fun getRenameableRangeAtOffset(document: Document, offset: Int): TextRange? {
                val psiFile = PsiDocumentManager.getInstance(project).getPsiFile(document) ?: return null
                val element = psiFile.findElementAt(offset)?.takeIf { isIdentifierLeaf(it) }
                    ?: psiFile.findElementAt(offset - 1)?.takeIf { isIdentifierLeaf(it) }
                    ?: return null
                return element.textRange
            }

            private fun isIdentifierLeaf(element: PsiElement): Boolean =
                when (element.node?.elementType) {
                    RtlumeTokenTypes.IDENTIFIER, RtlumeTokenTypes.ESCAPED_IDENTIFIER -> true
                    else -> false
                }
        }

        /**
         * `.vh`/`.svh` header files have no compilation context on their own and
         * produce noisy false-positive diagnostics when opened directly (PLAN.md
         * §4 M2 開工前偵察 + spec 4); other files use the platform default.
         */
        override val diagnosticsCustomizer = object : LspDiagnosticsSupport() {
            override fun shouldAskServerForDiagnostics(file: VirtualFile): Boolean = !isHeaderFile(file)

            override fun createAnnotation(
                holder: AnnotationHolder,
                diagnostic: Diagnostic,
                textRange: TextRange,
                quickFixes: List<IntentionAction>,
            ) {
                if (isHeaderFile(holder.currentAnnotationSession.file.virtualFile)) return
                super.createAnnotation(holder, diagnostic, textRange, quickFixes)
            }

            private fun isHeaderFile(file: VirtualFile?): Boolean =
                file != null &&
                    (file.extension.equals("vh", ignoreCase = true) || file.extension.equals("svh", ignoreCase = true))
        }
    }
}
