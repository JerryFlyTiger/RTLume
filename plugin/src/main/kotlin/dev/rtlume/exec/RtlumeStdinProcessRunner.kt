package dev.rtlume.exec

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessAdapter
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressManager
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Runs [commandLine], writing [stdin] to the process and capturing stdout/stderr -
 * both verible-verilog-format ([dev.rtlume.format.RtlumeFormattingService])
 * and verible-verilog-lint ([dev.rtlume.lint.RtlumeVeribleLintAnnotator]) take
 * the document over stdin (PLAN.md §4 M3 開工前偵察). Factored out of the
 * formatting service so M3c's lint annotator doesn't copy it (task
 * instruction for M3c).
 *
 * stdin is written on a pooled thread after the process starts, so a process that
 * never reads its stdin cannot block the wait loop: timeout and cancellation still
 * fire, and destroying the process breaks the pipe, which ends the write with an
 * [java.io.IOException] (ignored). If a [com.intellij.openapi.progress.ProgressIndicator]
 * is active on the calling thread, the process is destroyed when it is canceled.
 * [timeoutMs] <= 0 means no timeout.
 *
 * Why not the platform's `runProcess(timeout)` / `runProcessWithProgressIndicator`:
 * the indicator path of `CapturingProcessRunner` counts loop iterations x 10 ms instead
 * of reading a clock, and each iteration really takes about 13.7 ms, so a nominal 8 s
 * timeout lasts about 11 s. That made [dev.rtlume.format.RtlumeFormattingService]'s
 * process timeout lose to the platform's 10 s wall-clock deadline (PLAN.md M9 偵察結論).
 * The old no-indicator path was a single `waitFor(timeoutMs)` and was accurate. Both
 * now go through this one loop, which compares against a `nanoTime` deadline, so
 * behavior is the same either way: after a destroy it waits for the output readers
 * to finish and the exit code is set.
 */
object RtlumeStdinProcessRunner {

    private val LOG = Logger.getInstance(RtlumeStdinProcessRunner::class.java)

    private const val WAIT_INTERVAL_MS = 50L

    /**
     * [stdin] `null` means "write nothing": the process's stdin is closed right
     * away and no writer thread is started (PLAN.md §4 M11 D7, for tools such
     * as verilator that read files, not stdin). A non-null [stdin] behaves as before.
     *
     * [nanoTime] is a test seam for the deadline clock; production uses [System.nanoTime]. */
    fun run(
        commandLine: GeneralCommandLine,
        stdin: String?,
        timeoutMs: Int,
        nanoTime: () -> Long = System::nanoTime,
    ): ProcessOutput {
        val handler = OSProcessHandler(commandLine)
        val output = ProcessOutput()
        handler.addProcessListener(CapturingProcessAdapter(output))
        val indicator = ProgressManager.getInstance().progressIndicator
        val deadline = if (timeoutMs > 0) nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong()) else null

        try {
            handler.startNotify()
            if (stdin == null) {
                try {
                    handler.processInput.close()
                } catch (e: IOException) {
                    LOG.debug("stdin close failed: ${e.message}")
                }
            } else {
                ApplicationManager.getApplication().executeOnPooledThread {
                    try {
                        handler.processInput.writer(commandLine.charset).use { it.write(stdin) }
                    } catch (e: IOException) {
                        // Process exited early or was destroyed (EPIPE / closed pipe).
                        LOG.debug("stdin write ended: ${e.message}")
                    }
                }
            }
            while (!handler.waitFor(WAIT_INTERVAL_MS)) {
                val canceled = indicator?.isCanceled == true
                val timedOut = deadline != null && nanoTime() - deadline >= 0
                if (canceled || timedOut) {
                    if (!handler.isProcessTerminating && !handler.isProcessTerminated) {
                        handler.destroyProcess()
                    }
                    if (canceled) output.setCancelled() else output.setTimeout()
                    break
                }
            }
            // Same as the platform: after a destroy, wait for the process and its
            // output readers to finish so the captured output and exit code are final.
            if (handler.waitFor()) {
                if (!output.isExitCodeSet) output.exitCode = handler.process.exitValue()
            }
        } finally {
            // Don't leak the process when something escapes: an indicator that throws, or
            // executeOnPooledThread being rejected, once the handler is RUNNING. This does not
            // cover startNotify() failing before super.startNotify() moves the state
            // INITIAL -> RUNNING: destroyProcess() only queues while INITIAL, so nothing is killed.
            // (An interrupt does not escape: ProcessHandler.waitFor catches it and returns false.)
            if (!handler.isProcessTerminated) handler.destroyProcess()
        }
        return output
    }
}
