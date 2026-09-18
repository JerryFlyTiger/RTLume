package dev.rtlume.format

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutput
import com.intellij.formatting.service.AsyncDocumentFormattingService
import com.intellij.formatting.service.AsyncFormattingRequest
import com.intellij.formatting.service.FormattingService
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.lang.isRtlumeFile
import dev.rtlume.lsp.RtlumeLspNotifications
import dev.rtlume.project.RtlumeProjectPaths
import dev.rtlume.project.RtlumeProjectSettings
import java.nio.charset.StandardCharsets
import java.time.Duration

private val FEATURES: Set<FormattingService.Feature> = setOf(FormattingService.Feature.FORMAT_FRAGMENTS)
private val TIMEOUT: Duration = Duration.ofSeconds(10)

// Shorter than [TIMEOUT] on purpose (PLAN.md §4 M3b 第 1 輪冷讀 item 6): [TIMEOUT] is also
// the platform's own overall deadline for the whole formatting request (getTimeout()), which
// races the process's own timeout below if both are the same duration - the process should
// always lose that race first, so its own onError (with the real stderr) fires instead of the
// platform's generic "timed out" notification.
private val PROCESS_TIMEOUT: Duration = Duration.ofSeconds(8)

/**
 * Formats RTLume files with verible-verilog-format (PLAN.md §4 M3b spec 3).
 * slang-server itself has no formatting support yet, and the LSP client's
 * own formatting is disabled for our descriptor ([dev.rtlume.lsp.RtlumeLspClientDescriptor]'s
 * `LspFormattingDisabled`) so it never competes with this service.
 *
 * Shape copied from `python/python-black/.../BlackFormattingService.kt`
 * (PLAN.md §4 M3b spec 3 reference): `createFormattingTask` stays fast (just
 * builds the request), all the process work happens in [FormattingTask.run],
 * which runs off EDT under progress ([FormattingTask.isRunUnderProgress]).
 */
class RtlumeFormattingService : AsyncDocumentFormattingService() {

    override fun getFeatures(): Set<FormattingService.Feature> = FEATURES

    override fun canFormat(source: PsiFile): Boolean = source.virtualFile?.let { isRtlumeFile(it) } == true

    override fun getName(): String = "RTLume"

    override fun getNotificationGroupId(): String = RtlumeLspNotifications.GROUP_ID

    override fun getTimeout(): Duration = TIMEOUT

    override fun createFormattingTask(formattingRequest: AsyncFormattingRequest): FormattingTask {
        val context = formattingRequest.context
        val project = context.project
        val vFile = context.virtualFile
        val documentText = formattingRequest.documentText
        val stdinName = vFile?.name ?: "input.sv"

        // A whole-file request has exactly one range covering the whole
        // document - anything narrower (or with more than one range) is a
        // range/fragment format, which needs --lines (--lines is a silent
        // no-op against a file path, stdin-only - PLAN.md §4 M3 開工前偵察).
        // No ranges at all (item 7) means "format everything" too - without
        // this, toLinesArgument would join zero ranges into a bare, invalid
        // "--lines=".
        val ranges = formattingRequest.formattingRanges
        val isWholeFile = ranges.isEmpty() || (ranges.size == 1 && ranges[0].startOffset == 0 && ranges[0].endOffset == documentText.length)
        val linesArg = if (isWholeFile) null else toLinesArgument(documentText, ranges)

        val flagfile = RtlumeProjectSettings.getInstance(project).formatFlagfile
        val flagfileArg = if (flagfile.isNotBlank()) "--flagfile=" + RtlumeProjectPaths.toAbsolutePath(project, flagfile) else null

        return object : FormattingTask {
            override fun run() {
                when (val resolution = RtlumeVeribleFormatPathResolver.resolve()) {
                    is RtlumeExecutablePathResolver.Resolution.NotFound -> {
                        RtlumeLspNotifications.notifyFormatExecutableNotFound(project, resolution.configuredPath)
                        formattingRequest.onError("RTLume", "verible-verilog-format not found.")
                    }
                    is RtlumeExecutablePathResolver.Resolution.Found -> runFormat(resolution.path)
                }
            }

            private fun runFormat(executablePath: String) {
                val args = buildList {
                    add("--failsafe_success=false")
                    add("--stdin_name=$stdinName")
                    flagfileArg?.let { add(it) }
                    linesArg?.let { add(it) }
                    add("-")
                }
                val commandLine = GeneralCommandLine(executablePath)
                    .withParameters(args)
                    .withCharset(StandardCharsets.UTF_8)

                val output = try {
                    runWithStdin(commandLine, documentText, PROCESS_TIMEOUT.toMillis().toInt())
                } catch (e: Exception) {
                    formattingRequest.onError("RTLume", "Failed to run verible-verilog-format: ${e.message}")
                    return
                }

                if (output.isTimeout) {
                    formattingRequest.onError("RTLume", "verible-verilog-format timed out.")
                } else if (output.exitCode == 0) {
                    // Item 5: an unchanged result should still be reported via onTextReady, but
                    // with null - passing the (identical) text back makes the caller setText()
                    // the document and re-trigger a parse for no reason.
                    formattingRequest.onTextReady(if (output.stdout == documentText) null else output.stdout)
                } else {
                    val message = output.stderr.ifBlank { "verible-verilog-format failed (exit code ${output.exitCode})." }
                    val offset = parseErrorOffset(message, documentText)
                    if (offset != null) {
                        formattingRequest.onError("RTLume", message, offset)
                    } else {
                        formattingRequest.onError("RTLume", message)
                    }
                }
            }

            // Item 3: true here doesn't just mean "cancellation is allowed" without acting on
            // it - isRunUnderProgress() (below) makes the platform call run() from inside
            // coroutineToIndicator (AsyncDocumentFormattingSupportImpl.runAndAwaitTask), so a
            // real ProgressIndicator is active while runFormat's process runs; runWithStdin uses
            // it via runProcessWithProgressIndicator (below), which destroys the process once
            // that indicator is canceled - which the platform does on timeout or on a newer
            // formatDocument() call for the same document superseding this one.
            override fun cancel(): Boolean = true
            override fun isRunUnderProgress(): Boolean = true
        }
    }

    private fun runWithStdin(commandLine: GeneralCommandLine, stdin: String, timeoutMs: Int): ProcessOutput {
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

    companion object {
        /**
         * Converts formatting ranges (character offsets into [documentText])
         * into verible's `--lines=a-b,c-d` syntax: 1-based, inclusive, one
         * range per [TextRange] (PLAN.md §4 M3b spec 3). Line numbers are
         * computed against the formatter's own document snapshot, matching
         * `BlackFormattingService`'s reasoning: the live PSI document may
         * have changed since the snapshot was taken.
         */
        internal fun toLinesArgument(documentText: CharSequence, ranges: List<TextRange>): String {
            val newlineOffsets = mutableListOf<Int>()
            var i = documentText.indexOf('\n')
            while (i >= 0) {
                newlineOffsets.add(i)
                i = documentText.indexOf('\n', i + 1)
            }

            fun lineOf(offset: Int): Int {
                val idx = newlineOffsets.binarySearch(offset)
                return (if (idx >= 0) idx else -idx - 1) + 1
            }

            // Item 8: verible's --lines=a-b,c-d expects the ranges in ascending order;
            // formattingRanges isn't documented to arrive sorted.
            return "--lines=" + ranges.sortedBy { it.startOffset }.joinToString(",") { range ->
                val startLine = lineOf(range.startOffset)
                // An empty range's end offset is exclusive of nothing extra, but a
                // non-empty range's endOffset is exclusive - the last included line
                // is the one containing endOffset - 1 (clamped so an empty range
                // still yields a valid single-line range).
                val endLine = lineOf(maxOf(range.startOffset, range.endOffset - 1))
                "$startLine-$endLine"
            }
        }

        /**
         * Parses a `line:col` out of verible's stderr (e.g. `-: foo.sv:2:1:
         * syntax error ...`) and converts it into a character offset into
         * [documentText], for [AsyncFormattingRequest.onError]'s optional
         * offset parameter (PLAN.md §4 M3b spec 3: "能解析出 line:col 就帶
         * offset"). Returns null if no such position could be found.
         */
        internal fun parseErrorOffset(message: String, documentText: String): Int? {
            val match = Regex(""":(\d+):(\d+):""").find(message) ?: return null
            val line = match.groupValues[1].toIntOrNull() ?: return null
            val col = match.groupValues[2].toIntOrNull() ?: return null
            return lineColToOffset(documentText, line, col)
        }

        private fun lineColToOffset(documentText: String, line: Int, col: Int): Int {
            var offset = 0
            var currentLine = 1
            while (currentLine < line) {
                val next = documentText.indexOf('\n', offset)
                if (next < 0) return documentText.length
                offset = next + 1
                currentLine++
            }
            return (offset + (col - 1)).coerceIn(0, documentText.length)
        }
    }
}
