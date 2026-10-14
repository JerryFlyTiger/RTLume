package dev.rtlume.lint

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.toNioPathOrNull
import com.intellij.psi.PsiFile
import dev.rtlume.lang.isRtlumeFile
import dev.rtlume.lint.RtlumeVerilatorLintService.Outcome
import dev.rtlume.lsp.RtlumeLspNotifications
import dev.rtlume.project.RtlumeProjectSettings
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Optional verilator lint annotator (PLAN.md M11-C2, G1-G6). Verilator lints the
 * whole build filelist at once ([RtlumeVerilatorLintService]); this annotator
 * keeps only the messages that belong to the file being highlighted.
 *
 * Unlike [RtlumeVeribleLintAnnotator], `.vh`/`.svh` headers are linted too: a
 * warning inside a header carries the header's own path.
 */
class RtlumeVerilatorLintAnnotator :
    ExternalAnnotator<RtlumeVerilatorLintAnnotator.Info, List<RtlumeVerilatorMessage>>() {

    /**
     * [nioPath] is null for files without a real on-disk path (a light fixture's `temp:` files).
     * [baseDir] is the directory verilator ran in (the service's `projectRootProvider()`); a relative
     * path in its output is relative to it.
     */
    data class Info(val project: Project, val filePath: String, val nioPath: Path?, val baseDir: Path? = null)

    /** Same reasoning as [RtlumeVeribleLintAnnotator]: lint results must not depend on unrelated errors. */
    override fun collectInformation(file: PsiFile, editor: Editor, hasErrors: Boolean): Info? = collectInformation(file)

    override fun collectInformation(file: PsiFile): Info? {
        val project = file.project
        if (!RtlumeProjectSettings.getInstance(project).verilatorLintEnabled) return null
        val vFile = file.virtualFile ?: return null
        if (!isRtlumeFile(vFile)) return null
        val baseDir = RtlumeVerilatorLintService.getInstance(project).projectRootProvider()
        return Info(project, vFile.path, vFile.toNioPathOrNull(), baseDir)
    }

    override fun doAnnotate(collectedInfo: Info): List<RtlumeVerilatorMessage>? {
        // A canceled caller gets a ProcessCanceledException from lint(); it propagates untouched.
        val outcome = RtlumeVerilatorLintService.getInstance(collectedInfo.project).lint()
        return resultFor(collectedInfo, outcome)
    }

    override fun apply(file: PsiFile, annotationResult: List<RtlumeVerilatorMessage>?, holder: AnnotationHolder) {
        if (annotationResult.isNullOrEmpty()) return
        val document = file.viewProvider.document ?: return

        for (message in annotationResult) {
            val position = toPosition(document, message) ?: continue
            val code = message.code ?: continue
            val builder = holder.newAnnotation(HighlightSeverity.WARNING, "[verilator $code] ${message.text}")
                .range(position.range)
            (if (position.afterEndOfLine) builder.afterEndOfLine() else builder).create()
        }
    }

    /** Where to put an annotation: [range] in the current document, [afterEndOfLine] for an empty line. */
    internal data class Position(val range: TextRange, val afterEndOfLine: Boolean)

    companion object {
        private val LOG = Logger.getInstance(RtlumeVerilatorLintAnnotator::class.java)

        /** G2: maps a service [outcome] to this file's messages, notifying where the user must act. */
        internal fun resultFor(info: Info, outcome: Outcome?): List<RtlumeVerilatorMessage>? = when (outcome) {
            null -> null
            Outcome.Disabled -> null
            is Outcome.NotFound -> {
                RtlumeLspNotifications.notifyVerilatorNotFound(info.project, outcome.configuredPath)
                null
            }
            Outcome.NeedsBuildFile -> {
                RtlumeLspNotifications.notifyVerilatorNeedsBuildFile(info.project)
                null
            }
            is Outcome.Skipped -> {
                LOG.info("verilator lint skipped: ${outcome.reason}")
                null
            }
            is Outcome.ConfigProblem -> {
                RtlumeLspNotifications.notifyVerilatorLintFailed(info.project, outcome.text)
                null
            }
            is Outcome.Messages -> ownWarnings(outcome.messages, info)
        }

        /** G3 over a whole result: the path comparison runs once per distinct path, not once per message. */
        private fun ownWarnings(messages: List<RtlumeVerilatorMessage>, info: Info): List<RtlumeVerilatorMessage> {
            val identity = FileIdentity(info.filePath, info.nioPath, info.baseDir)
            val matches = HashMap<String, Boolean>()
            return messages
                .filter { hasLocation(it) && it.path!!.let { p -> matches.getOrPut(p) { identity.matches(p) } } }
                .distinct()
        }

        private fun hasLocation(message: RtlumeVerilatorMessage): Boolean =
            !message.isError && message.code != null && message.path != null && message.line != null

        /** G3 (D4): a located, coded warning of the file at [filePath]. */
        internal fun isOwnWarning(
            message: RtlumeVerilatorMessage,
            filePath: String,
            nioPath: Path?,
            baseDir: Path? = null,
        ): Boolean {
            if (!hasLocation(message)) return false
            return samePath(message.path!!, filePath, nioPath, baseDir)
        }

        /**
         * Both sides normalized and equal, or equal after `toRealPath()` (macOS `/tmp` ->
         * `/private/tmp`); an IOException (e.g. a path that does not exist) counts as not equal.
         * A relative [messagePath] is resolved against [baseDir] first when there is one. Without
         * a [nioPath] the plain path strings are compared.
         */
        internal fun samePath(messagePath: String, filePath: String, nioPath: Path?, baseDir: Path? = null): Boolean =
            FileIdentity(filePath, nioPath, baseDir).matches(messagePath)

        /**
         * G4 (D5): the range of [message] in the current [document], always within its line.
         * Null when the line is out of range. A missing column marks the whole line; an
         * empty range (empty line) is a zero-length range at the line start, shown after the line end.
         */
        internal fun toPosition(document: Document, message: RtlumeVerilatorMessage): Position? {
            val line = message.line ?: return null
            if (line < 1 || line > document.lineCount) return null
            val lineStart = document.getLineStartOffset(line - 1)
            val lineEnd = document.getLineEndOffset(line - 1)
            val lineText = document.charsSequence.subSequence(lineStart, lineEnd).toString()
            val column = message.column
            val span = if (column == null) {
                RtlumeLineSpan(0, lineText.length)
            } else {
                RtlumeVerilatorOutputParser.toLineSpan(lineText, column, message.markerLength)
            }
            val start = lineStart + span.start
            val end = lineStart + span.endExclusive
            if (start >= end) return Position(TextRange(lineStart, lineStart), afterEndOfLine = true)
            return Position(TextRange(start, end), afterEndOfLine = false)
        }
    }

    /** The file being highlighted; [matches] tells whether a verilator-printed path names it. */
    private class FileIdentity(private val filePath: String, private val nioPath: Path?, private val baseDir: Path?) {
        private val normalized = nioPath?.normalize()
        private val realPath: Path? by lazy {
            try { nioPath?.toRealPath() } catch (e: IOException) { null }
        }

        fun matches(messagePath: String): Boolean {
            if (nioPath == null) return messagePath == filePath
            var a = try { Path.of(messagePath) } catch (e: InvalidPathException) { return false }
            if (!a.isAbsolute && baseDir != null) a = baseDir.resolve(a)
            a = a.normalize()
            if (a == normalized) return true
            return try {
                a.toRealPath() == realPath
            } catch (e: IOException) {
                false
            }
        }
    }
}
