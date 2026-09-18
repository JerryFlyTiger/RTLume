package dev.rtlume.exec

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.progress.ProgressManager

/**
 * Runs [commandLine], writing [stdin] to the process once it starts and
 * capturing stdout/stderr - both verible-verilog-format ([dev.rtlume.format.RtlumeFormattingService])
 * and verible-verilog-lint ([dev.rtlume.lint.RtlumeVeribleLintAnnotator]) take
 * the document over stdin (PLAN.md §4 M3 開工前偵察). Factored out of the
 * formatting service so M3c's lint annotator doesn't copy it (task
 * instruction for M3c).
 *
 * If a [com.intellij.openapi.progress.ProgressIndicator] is active on the
 * calling thread, the process is tied to it (destroyed if the indicator is
 * canceled); otherwise it just runs with a plain timeout.
 */
object RtlumeStdinProcessRunner {

    fun run(commandLine: GeneralCommandLine, stdin: String, timeoutMs: Int): ProcessOutput {
        val handler = CapturingProcessHandler(commandLine)
        handler.addProcessListener(object : ProcessListener {
            override fun startNotified(event: ProcessEvent) {
                handler.processInput.writer(commandLine.charset).use { it.write(stdin) }
            }
        })
        val indicator = ProgressManager.getInstance().progressIndicator
        return if (indicator != null) {
            handler.runProcessWithProgressIndicator(indicator, timeoutMs, true)
        } else {
            handler.runProcess(timeoutMs, true)
        }
    }
}
