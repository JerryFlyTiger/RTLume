package dev.rtlume.trace

import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.util.navigateOrShowPopup
import dev.rtlume.lang.isRtlumeFile
import java.util.concurrent.CancellationException

/**
 * PLAN.md M15b: "Show Signal Drivers" / "Show Signal Loads" on the editor popup menu. Visible only in RTLume files;
 * the server state is not consulted in [update] (a missing server is reported as a hint when the action runs).
 * The actual tracing lives in [RtlumeSignalTrace], the wording in [RtlumeSignalTracePresentation].
 */
abstract class RtlumeSignalTraceAction(internal val direction: RtlumeSignalTraceDirection) : AnAction(), DumbAware {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible =
            isAvailable(e.project, e.getData(CommonDataKeys.EDITOR), e.getData(CommonDataKeys.VIRTUAL_FILE))
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        val offset = editor.caretModel.offset
        ProgressManager.getInstance().run(TraceTask(project, editor, file, offset, direction, titleFor(direction)))
    }

    internal class TraceTask(
        project: Project,
        private val editor: Editor,
        private val file: VirtualFile,
        private val offset: Int,
        private val direction: RtlumeSignalTraceDirection,
        title: String,
    ) : Task.Backgroundable(project, title, true) {

        @Volatile internal var client: LspClient? = null
        @Volatile internal var outcome: RtlumeSignalTraceOutcome? = null

        override fun run(indicator: ProgressIndicator) {
            rethrowingAsProcessCanceled {
                val found = RtlumeSignalTrace.runningClient(myProject!!)
                val result = if (found == null) {
                    RtlumeSignalTraceResult.NoServer
                } else {
                    RtlumeSignalTrace.trace(found, file, editor.document, offset, direction)
                }
                client = found
                outcome = RtlumeSignalTracePresentation.present(result, direction)
            }
        }

        override fun onSuccess() {
            val project = myProject ?: return
            if (project.isDisposed || editor.isDisposed) return
            when (val o = outcome ?: return) {
                is RtlumeSignalTraceOutcome.Navigate -> {
                    val c = checkNotNull(client) { "Navigate outcome without an LSP client" }
                    navigateOrShowPopup(c, o.locations, o.title, null)
                }
                is RtlumeSignalTraceOutcome.Hint ->
                    HintManager.getInstance().showInformationHint(editor, StringUtil.escapeXmlEntities(o.text))
            }
        }
    }

    companion object {
        /** Visibility rule, free of action infrastructure so tests can call it directly. */
        internal fun isAvailable(project: Project?, editor: Editor?, file: VirtualFile?): Boolean =
            project != null && editor != null && file != null && isRtlumeFile(file)

        internal fun titleFor(direction: RtlumeSignalTraceDirection): String =
            if (direction == RtlumeSignalTraceDirection.DRIVERS) "Finding signal drivers" else "Finding signal loads"

        /** Runs [block], converting a non-PCE [CancellationException] via [asProcessCanceled]; other throwables pass. */
        internal inline fun <T> rethrowingAsProcessCanceled(block: () -> T): T =
            try {
                block()
            } catch (e: CancellationException) {
                throw asProcessCanceled(e)
            }

        /**
         * `CoreProgressManager` is silent only for [ProcessCanceledException]; any other [CancellationException]
         * would surface as an error notification, so it is wrapped. A PCE is returned as is.
         */
        internal fun asProcessCanceled(e: CancellationException): ProcessCanceledException =
            e as? ProcessCanceledException ?: ProcessCanceledException(e)
    }
}

class RtlumeShowSignalDriversAction : RtlumeSignalTraceAction(RtlumeSignalTraceDirection.DRIVERS)

class RtlumeShowSignalLoadsAction : RtlumeSignalTraceAction(RtlumeSignalTraceDirection.LOADS)
