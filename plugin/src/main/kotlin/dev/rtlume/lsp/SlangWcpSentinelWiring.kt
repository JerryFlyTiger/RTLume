package dev.rtlume.lsp

import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputType
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.Key
import java.util.concurrent.CancellationException

/** Creates a sentinel and feeds it only the handler's stderr text. The listener swallows ordinary exceptions; ProcessCanceledException and CancellationException are rethrown. */
internal fun attachWcpSentinel(handler: ProcessHandler): SlangWcpSentinel {
    val sentinel = SlangWcpSentinel()
    handler.addProcessListener(object : ProcessListener {
        override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
            if (!ProcessOutputType.isStderr(outputType)) return
            try {
                sentinel.feed(event.text)
            } catch (e: ProcessCanceledException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.getInstance(SlangWcpSentinel::class.java).warn("WCP sentinel failed to read stderr text", e)
            }
        }
    })
    return sentinel
}
