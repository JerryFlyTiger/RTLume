package dev.rtlume.run.waveform.embedded

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import dev.rtlume.lsp.RtlumeLspNotifications

/**
 * [WcpBridge.Host] for the embedded viewer. Looks up [EmbeddedWaveformHost.current] on every call (the EP is
 * dynamic, so nothing is cached). The EP implementation lives in an optional module and can fail to link,
 * so every call swallows `Exception` and `LinkageError`.
 */
internal class EmbeddedHostAdapter(private val project: Project) : WcpBridge.Host {
    override fun requestShow() {
        guarded("requestShow") {
            if (!project.isDisposed) EmbeddedWaveformHost.current()?.show(project)
        }
    }

    /** Log only: slang restarts also land here, and the opener already notified when the file was opened. */
    override fun linkLost(reason: WcpTcpSession.CloseReason) {
        guarded("linkLost") { LOG.info("WCP link lost: $reason") }
    }

    override fun viewerNotReady() {
        guarded("viewerNotReady") {
            if (!project.isDisposed) RtlumeLspNotifications.notifyEmbeddedViewerNotReady(project)
        }
    }

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            LOG.warn("Embedded host adapter $what failed", e)
        } catch (e: LinkageError) {
            LOG.warn("Embedded host adapter $what failed", e)
        }
    }

    private companion object {
        val LOG = Logger.getInstance(EmbeddedHostAdapter::class.java)
    }
}
