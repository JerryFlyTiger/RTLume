package dev.rtlume.lsp

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.BaseProcessHandler
import com.intellij.execution.process.OSProcessHandler
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.Lsp4jClient
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspCommunicationChannel
import com.intellij.platform.lsp.api.LspServerListener
import com.intellij.platform.lsp.api.LspServerNotificationsHandler
import com.intellij.platform.lsp.api.ProjectWideLspClientDescriptor
import com.intellij.platform.lsp.api.customization.LspCallHierarchyDisabled
import com.intellij.platform.lsp.api.customization.LspCodeLensSupport
import com.intellij.platform.lsp.api.customization.LspCustomization
import com.intellij.platform.lsp.api.customization.LspDiagnosticsSupport
import com.intellij.platform.lsp.api.customization.LspDocumentHighlightsSupport
import com.intellij.platform.lsp.api.customization.LspFormattingDisabled
import com.intellij.platform.lsp.api.customization.LspRenameSupport
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.io.BaseDataReader
import com.intellij.util.io.BaseOutputReader
import dev.rtlume.hierarchy.RtlumeHierarchyReveal
import dev.rtlume.lang.RtlumeTokenTypes
import dev.rtlume.lang.isRtlumeFile
import dev.rtlume.lang.isRtlumeFileType
import dev.rtlume.lsp.encoding.LspTranscodingProcess
import dev.rtlume.project.RtlumeCompilationSourceSync
import dev.rtlume.run.waveform.embedded.EmbeddedLaunch
import java.awt.event.MouseEvent
import java.util.concurrent.atomic.AtomicBoolean
import org.eclipse.lsp4j.CodeLens
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.InitializeResult
import org.jetbrains.annotations.TestOnly

/** The command of slang-server's "Go to Instantiation" code lens (PLAN.md M13-6). */
private const val COMMAND_GO_TO_INSTANTIATION = "slang.activateInstance"

/** The command of slang-server's "show in hierarchy" code lens (PLAN.md M17-A2); handled here, never sent to the server. */
private const val COMMAND_SHOW_IN_HIERARCHY = "slang.showInHierarchy"

/** The command of slang-server's quick pick code lens (PLAN.md M17-B1); the server asks the client to show the menu. */
private const val COMMAND_QUICK_PICK = "slang.quickPick"

/**
 * Where a clicked showInHierarchy lens goes. Production always calls [RtlumeHierarchyReveal.reveal]; headless tests
 * cannot run that path to its end (MockToolWindow.show never runs its callback), so they swap [handler] to capture
 * `(project, hierPath)` and must restore it in `finally`.
 */
internal object RtlumeShowInHierarchyDispatch {
    private val default: (Project, String) -> Unit = { project, hierPath -> RtlumeHierarchyReveal.reveal(project, hierPath) }

    @Volatile
    internal var handler: (Project, String) -> Unit = default

    @TestOnly
    internal fun resetForTest() {
        handler = default
    }
}

/**
 * The two false-positive diagnostic shapes from PLAN.md §4 M2 未解決事項 4
 * (confirmed message strings against real slang-server v0.3.0 with no build
 * file). `matchEntire`, not `find`, is used against these - anchored to the
 * whole message so an unrelated diagnostic that merely contains similar text
 * is never suppressed.
 */
private val UNKNOWN_MACRO_MESSAGE = Regex("""unknown macro or compiler directive '`(.+)'""")
private val UNDECLARED_IDENTIFIER_MESSAGE = Regex("""use of undeclared identifier '(.+)'""")

/**
 * The pure decision behind [RtlumeLspClientDescriptor]'s diagnostics filter,
 * split out from the platform call site so both branches - including the
 * dumb-mode one - can be covered by a plain unit test. Driving it through
 * `myFixture.doHighlighting()` cannot reach the dumb branch: that call
 * instantiates a fresh `TestDaemonCodeAnalyzerImpl` per invocation which
 * waits for smart mode, and nothing in test code can override that, so
 * forcing dumb mode around it deadlocks.
 *
 * PLAN.md §4 M2 未解決事項 4: drop exactly these two message shapes when the
 * named symbol is genuinely declared in *another* RTLume file of the project
 * ([RtlumeUnitScopeIndex]) - a real typo has no entry anywhere and still
 * shows. [isDeclaredInAnotherFile] is only consulted in smart mode; while the
 * index isn't ready yet (dumb mode), a matching message is dropped
 * unconditionally instead of querying a half-built index or risking
 * [com.intellij.openapi.project.IndexNotReadyException]; the daemon re-runs
 * once indexing finishes, so this is only a brief false negative, not a
 * permanently missed suppression.
 */
internal fun shouldSuppressCrossFileFalsePositive(
    message: String,
    isDumb: Boolean,
    isDeclaredInAnotherFile: (key: String) -> Boolean,
): Boolean {
    val key = UNKNOWN_MACRO_MESSAGE.matchEntire(message)?.let { RtlumeUnitScopeIndex.macroKey(it.groupValues[1]) }
        ?: UNDECLARED_IDENTIFIER_MESSAGE.matchEntire(message)?.let { RtlumeUnitScopeIndex.unitKey(it.groupValues[1]) }
        ?: return false
    if (isDumb) return true
    return isDeclaredInAnotherFile(key)
}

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
 *
 * @param darkfield when non-null, the process launched is darkfield-lsp (which
 * in turn starts slang-server from [serverPath]) instead of slang-server
 * directly; it also changes the display name and the unexpected-stop message.
 */
class RtlumeLspClientDescriptor(
    project: Project,
    private val serverPath: String,
    private val communicationChannel: LspCommunicationChannel = LspCommunicationChannel.StdIO,
    /** Non-null launches slang-server through darkfield-lsp (PLAN.md M12); see [RtlumeDarkfieldPathResolver]. */
    val darkfield: RtlumeDarkfieldPathResolver.Resolution.Found? = null,
) : ProjectWideLspClientDescriptor(project, if (darkfield != null) "RTLume (darkfield-lsp)" else "RTLume (slang-server)") {

    override fun isSupportedFile(file: VirtualFile): Boolean = isRtlumeFile(file)

    override val lspCommunicationChannel: LspCommunicationChannel = communicationChannel

    /** Wraps the platform handler so a server-side codeLens refresh also advances the PSI modification count (F9, [RtlumeLsp4jClient]). */
    override fun createLsp4jClient(handler: LspServerNotificationsHandler): Lsp4jClient = RtlumeLsp4jClient(project, handler)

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
     *
     * With [darkfield] set, the launched executable is darkfield-lsp instead,
     * given slang-server as `--slang-server <serverPath>` (plus `--uvm-src <dir>`
     * when configured); the working directory is the same.
     */
    override fun createCommandLine(): GeneralCommandLine {
        val commandLine = if (darkfield != null) {
            GeneralCommandLine(darkfield.lspPath, "--slang-server", serverPath).apply {
                if (darkfield.uvmSrcDir != null) addParameters("--uvm-src", darkfield.uvmSrcDir)
            }
        } else {
            GeneralCommandLine(serverPath)
        }
        commandLine.withWorkDirectory(roots.firstOrNull()?.path)
        // M32: embedded waveform viewer environment; must come after every other environment setting.
        EmbeddedLaunch.prepare(project, darkfield != null)?.let { EmbeddedLaunch.applyTo(commandLine, it) }
        return commandLine
    }

    /**
     * slang-server v0.3.0 speaks UTF-8 *byte* columns in `Position.character` while the platform
     * uses UTF-16, and its incremental `didChange` corrupts its own copy of any line holding
     * non-ASCII text (PLAN.md M10-1 偵察結論). Over stdio the real process is therefore wrapped in
     * [LspTranscodingProcess], which converts positions in both directions and downgrades the
     * server's sync mode to Full. Mirrors the platform default
     * (`LspClientDescriptor.startServerProcess`) except for the wrapped process; other channels
     * (the test-only socket one) use the platform implementation unchanged.
     */
    @Throws(ExecutionException::class)
    override fun startServerProcess(): BaseProcessHandler<*> {
        wcpSentinel = null
        if (lspCommunicationChannel != LspCommunicationChannel.StdIO) {
            return super.startServerProcess()
        }
        val commandLine = createCommandLine().withCharset(Charsets.UTF_8)
        thisLogger().info("$this: starting LSP server (position transcoding): $commandLine")
        val process = LspTranscodingProcess(commandLine.createProcess())
        val handler = object : OSProcessHandler(process, commandLine.commandLineString, Charsets.UTF_8) {
            override fun readerOptions(): BaseOutputReader.Options = object : BaseOutputReader.Options() {
                override fun policy(): BaseDataReader.SleepingPolicy = BaseOutputReader.Options.forMostlySilentProcess().policy()

                // Must not lose '\r' in "\r\n": it affects char count, which must match `Content-Length`.
                override fun splitToLines(): Boolean = false
            }
        }
        wcpSentinel = attachWcpSentinel(handler)
        return handler
    }

    /**
     * M33: tracks slang's WCP link state for the server process started last (null before the first
     * start and on non-StdIO channels). A fresh sentinel per start, so a restart forgets a dead link.
     */
    @Volatile
    var wcpSentinel: SlangWcpSentinel? = null
        private set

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
        /**
         * PLAN.md §4 M3a spec 2(a): sends the project's compilation source
         * every time this exact server instance finishes initializing -
         * `setBuildFile`/`setTopLevel` only live in slang-server's memory
         * and are lost on every restart (M3 開工前偵察). `serverInitialized`
         * itself is not passed the [com.intellij.platform.lsp.api.LspClient]
         * it fired for, so it's found by identity among
         * [LspClientManager.getClients] - inside the pooled task's read action,
         * see the comment there. A miss is logged at WARN, never silent.
         *
         * The actual send is dispatched onto a pooled thread rather than run
         * inline here (第 1 輪冷讀 item 1): this callback runs on lsp4j's
         * single read-dispatch thread (`Lsp4jServerConnector.kt:71-95,108-118`),
         * and [RtlumeCompilationSourceSync.onServerInitialized] blocks on
         * `client.sendRequestSync`, whose completion is only observed by that
         * *same* thread reading the response off the wire - a self-deadlock
         * that resolved only via the 10s request timeout. Measured before
         * this fix: `RtlumeSelfDeadlockRegressionTest` recorded the response
         * consistently at ~10000ms (the timeout); after moving to a pooled
         * thread it's a few ms.
         *
         * Wrapped in try/catch: an uncaught exception here would otherwise
         * surface through the platform's own listener-dispatch machinery as
         * an apparent server startup failure (item 11), which is misleading -
         * this code runs well after the server has already started fine.
         */
        override fun serverInitialized(params: InitializeResult) {
            ApplicationManager.getApplication().executeOnPooledThread {
                try {
                    // Looked up inside a blocking read action on purpose. The platform's
                    // `LspClientManagerImpl.ensureStarted` calls `client.start()` and then
                    // `lspClients.add(client)` inside the *same* write action. Causal chain:
                    // write lock held -> start() submits the connect -> lsp4j's listener
                    // thread calls serverInitialized -> this task is submitted. So this
                    // task's read lock is always queued behind that write action, and by the
                    // time the lookup runs the client is registered. A lookup outside it (or
                    // on the lsp4j thread) can run before `add` under load and silently miss.
                    // Relies on that platform implementation detail.
                    val client = ReadAction.computeBlocking<LspClient?, RuntimeException> {
                        LspClientManager.getInstance(project)
                            .getClients(RtlumeLspIntegrationProvider::class.java)
                            .firstOrNull { it.descriptor === this@RtlumeLspClientDescriptor }
                    }
                    if (client == null) {
                        thisLogger().warn(
                            "RTLume LSP client was not registered (or already stopped) in LspClientManager when serverInitialized ran; " +
                                "skipping compilation source sync (setTopLevel/setBuildFile not sent)",
                        )
                        return@executeOnPooledThread
                    }
                    RtlumeCompilationSourceSync.onServerInitialized(project, client)
                } catch (e: ProcessCanceledException) {
                    throw e
                } catch (e: Exception) {
                    thisLogger().warn("RtlumeCompilationSourceSync.onServerInitialized failed", e)
                }
            }
        }

        override fun serverStopped(shutdownNormally: Boolean) {
            if (!shutdownNormally && hasNotifiedShutdownUnexpectedly.compareAndSet(false, true)) {
                RtlumeLspNotifications.notifyServerShutdownUnexpectedly(project, if (darkfield != null) RtlumeLspNotifications.DARKFIELD_SERVER_NAME else "slang-server")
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
         * Same-symbol highlighting under the caret (PLAN.md M13 第 2 類): the platform default of
         * `shouldAskServerForDocumentHighlights` is true only for TEXT/textmate files, so RTLume
         * files must opt in. slang-server declares documentHighlight.
         */
        override val documentHighlightsCustomizer = object : LspDocumentHighlightsSupport() {
            override fun shouldAskServerForDocumentHighlights(psiFile: PsiFile): Boolean = isRtlumeFileType(psiFile.fileType)
        }

        /**
         * All three of slang-server's lenses are displayed (PLAN.md M13-6, M17-A2, M17-B1). "Go to Instantiation"
         * (`slang.activateInstance`) is executed by the server via the platform default. "Show in hierarchy"
         * (`slang.showInHierarchy`) is a VS Code-side command the server doesn't know, so a click is handled
         * here: it opens the RTLume hierarchy panel on `hierPath` and never goes to the server.
         * `slang.quickPick` is VS Code-side too: a click shows a popup of the items ([RtlumeQuickPick]) and the
         * chosen item's `value` goes back to the server as an `executeCommand(onSelectCommand, [value])`.
         * `shouldAskServerForCodeLenses` keeps the platform default.
         */
        override val codeLensCustomizer = object : LspCodeLensSupport() {
            override fun shouldDisplayCodeLens(file: VirtualFile, codeLens: CodeLens): Boolean =
                when (codeLens.command?.command) {
                    COMMAND_GO_TO_INSTANTIATION, COMMAND_SHOW_IN_HIERARCHY, COMMAND_QUICK_PICK -> true
                    else -> false
                }

            override fun codeLensClicked(lspClient: LspClient, contextFile: VirtualFile, command: Command, mouseEvent: MouseEvent?) {
                when (command.command) {
                    COMMAND_SHOW_IN_HIERARCHY -> showInHierarchy(command)
                    COMMAND_QUICK_PICK -> quickPick(lspClient, command, mouseEvent)
                    else -> super.codeLensClicked(lspClient, contextFile, command, mouseEvent)
                }
            }

            private fun showInHierarchy(command: Command) {
                val hierPath = hierPathOf(command)
                if (hierPath == null) {
                    thisLogger().warn("ignoring malformed $COMMAND_SHOW_IN_HIERARCHY arguments: ${command.arguments}")
                    return
                }
                RtlumeShowInHierarchyDispatch.handler(project, hierPath)
            }

            private fun quickPick(lspClient: LspClient, command: Command, mouseEvent: MouseEvent?) {
                val pick = RtlumeQuickPick.parse(command)
                if (pick == null) {
                    thisLogger().warn("ignoring malformed $COMMAND_QUICK_PICK arguments: ${command.arguments}")
                    return
                }
                RtlumeQuickPick.show(project, pick, mouseEvent) { item ->
                    // Fire and forget: keeps the EDT free, and the server reports a failed command via showMessage itself.
                    lspClient.sendNotification {
                        it.workspaceService.executeCommand(ExecuteCommandParams(pick.onSelectCommand, listOf(item.value)))
                    }
                }
            }

            /** `arguments[0]` is `{"hierPath": "...", ...}` (a Gson JsonObject from lsp4j); null for any other shape. */
            private fun hierPathOf(command: Command): String? {
                val first = command.arguments?.firstOrNull() as? JsonObject ?: return null
                val value = first.get("hierPath") as? JsonPrimitive ?: return null
                if (!value.isString) return null
                return value.asString.takeIf { it.isNotEmpty() }
            }
        }

        /**
         * slang-server's callHierarchy is signal driver tracing, not a call hierarchy: functions,
         * tasks and modules return nothing and the root node jumps to the file head, which would
         * mislead (PLAN.md M13-6).
         */
        override val callHierarchyCustomizer = LspCallHierarchyDisabled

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
                val file = holder.currentAnnotationSession.file.virtualFile
                if (isHeaderFile(file)) return
                if (isSuppressedCrossFileFalsePositive(diagnostic, file)) return
                super.createAnnotation(holder, diagnostic, textRange, quickFixes)
            }

            private fun isHeaderFile(file: VirtualFile?): Boolean =
                file != null &&
                    (file.extension.equals("vh", ignoreCase = true) || file.extension.equals("svh", ignoreCase = true))

            private fun isSuppressedCrossFileFalsePositive(diagnostic: Diagnostic, file: VirtualFile?): Boolean {
                if (file == null) return false
                return shouldSuppressCrossFileFalsePositive(diagnostic.message, DumbService.isDumb(project)) { key ->
                    FileBasedIndex.getInstance()
                        .getContainingFiles(RtlumeUnitScopeIndex.NAME, key, GlobalSearchScope.projectScope(project))
                        .any { it != file }
                }
            }
        }
    }
}
