package dev.rtlume.lint

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.toNioPathOrNull
import com.intellij.psi.PsiFile
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.exec.RtlumeStdinProcessRunner
import dev.rtlume.lang.isRtlumeFile
import dev.rtlume.lsp.RtlumeLspNotifications
import dev.rtlume.project.RtlumeProjectPaths
import dev.rtlume.project.RtlumeProjectSettings
import java.nio.charset.StandardCharsets
import java.time.Duration

private val TIMEOUT: Duration = Duration.ofSeconds(5)

/**
 * Optional verible-verilog-lint annotator (PLAN.md §4 M3c spec 2). Runs on
 * every daemon highlighting pass, not just on save (PLAN.md §4 M3「決定」),
 * independent of slang-server's own LSP diagnostics pass - the two are
 * separate pipelines that don't override each other (PLAN.md §4 M3 開工前偵察:
 * "跟 LSP 診斷是兩條獨立管線...不會互相覆蓋").
 *
 * Only rule violations are annotated, never syntax errors: slang-server
 * already reports those, and duplicating them here would be noisy (M3c spec
 * 2). [RtlumeVeribleLintOutputParser] does the filtering.
 *
 * Registered twice in plugin.xml, once per RTLume language (SystemVerilog,
 * Verilog) - `externalAnnotator`'s `language` attribute is mandatory and
 * language-specific, unlike [dev.rtlume.format.RtlumeFormattingService]'s
 * `canFormat()`-based dispatch.
 */
class RtlumeVeribleLintAnnotator : ExternalAnnotator<RtlumeVeribleLintAnnotator.Info, List<RtlumeLintViolation>>() {

    data class Info(val project: Project, val documentText: String, val rulesConfigPath: String?)

    /**
     * Overrides the 3-arg overload directly instead of the 1-arg
     * [ExternalAnnotator.collectInformation] it normally delegates to: the
     * default delegation skips calling this entirely when [hasErrors] is
     * true, which would make lint results depend on whatever unrelated
     * errors slang-server's own (separate) diagnostics pass reported -
     * contradicting "兩條獨立管線...不會互相覆蓋" above.
     */
    override fun collectInformation(file: PsiFile, editor: Editor, hasErrors: Boolean): Info? = collectInformation(file)

    override fun collectInformation(file: PsiFile): Info? {
        val project = file.project
        if (!RtlumeProjectSettings.getInstance(project).veribleLintEnabled) return null

        val vFile = file.virtualFile ?: return null
        if (!isRtlumeFile(vFile)) return null
        // M3c spec 2: ".vh"/".svh" headers are never linted standalone - same
        // reasoning as M2's diagnostics filtering (a header parsed on its own
        // is always a syntax error).
        if (vFile.extension?.lowercase() in setOf("vh", "svh")) return null

        val rulesConfigFile = RtlumeProjectPaths.projectRoot(project)?.findChild(".rules.verible_lint")
        // --rules_config only makes sense as a real on-disk path (verible is
        // a separate process, not aware of the IDE's VFS) - only pass it when
        // rulesConfigFile actually has one (M3c 第 2 輪冷讀 item 1: `fileSystem
        // is LocalFileSystem` is always true here, since TempFileSystem also
        // extends LocalFileSystem, so it doesn't tell a light test fixture's
        // in-memory temp: root apart from a real file). toNioPathOrNull()
        // returns null for such in-memory files, which would otherwise
        // produce a path verible can't open, silently failing the whole lint
        // run instead of just skipping the config.
        val rulesConfigPath = if (
            rulesConfigFile != null &&
            rulesConfigFile.exists() &&
            !rulesConfigFile.isDirectory
        ) {
            rulesConfigFile.toNioPathOrNull()?.toString()
        } else {
            null
        }

        return Info(project, file.text, rulesConfigPath)
    }

    override fun doAnnotate(collectedInfo: Info): List<RtlumeLintViolation>? {
        val executablePath = when (val resolution = RtlumeVeribleLintPathResolver.resolve()) {
            is RtlumeExecutablePathResolver.Resolution.NotFound -> {
                RtlumeLspNotifications.notifyLintExecutableNotFound(collectedInfo.project, resolution.configuredPath)
                return null
            }
            is RtlumeExecutablePathResolver.Resolution.Found -> resolution.path
        }

        val args = buildList {
            collectedInfo.rulesConfigPath?.let { add("--rules_config=$it") }
            add("-")
        }
        val commandLine = GeneralCommandLine(executablePath)
            .withParameters(args)
            .withCharset(StandardCharsets.UTF_8)

        val output = try {
            RtlumeStdinProcessRunner.run(commandLine, collectedInfo.documentText, TIMEOUT.toMillis().toInt())
        } catch (e: ProcessCanceledException) {
            // M3c 第 1 輪冷讀 item 5: a bare `catch (e: Exception)` also
            // swallows PCE, which the platform relies on propagating to
            // cancel the enclosing read action/progress - rethrow before the
            // catch-all below.
            throw e
        } catch (e: Exception) {
            return null
        }

        // M3c spec 2: "逾時就殺掉程序、不標記" - CapturingProcessHandler's
        // destroyOnTimeout=true (see RtlumeStdinProcessRunner) already killed
        // it; isTimeout tells that apart from a real completed run. Likewise
        // for isCancelled (item 4): the indicator this ran under
        // (RtlumeStdinProcessRunner's runProcessWithProgressIndicator) was
        // canceled, so the result is stale and must not be annotated either.
        if (output.isTimeout || output.isCancelled) return null

        return RtlumeVeribleLintOutputParser.parse(output.stdout, output.stderr)
    }

    override fun apply(file: PsiFile, annotationResult: List<RtlumeLintViolation>?, holder: AnnotationHolder) {
        if (annotationResult.isNullOrEmpty()) return
        val document = file.viewProvider.document ?: return

        for (violation in annotationResult) {
            val range = toTextRange(document, violation) ?: continue
            holder.newAnnotation(HighlightSeverity.WARNING, "${violation.message} [${violation.rule}]")
                .range(range)
                .create()
        }
    }

    companion object {
        /**
         * Converts a 1-based line/col(-colEnd) violation into a character
         * [TextRange]. [RtlumeLintViolation.colEnd] is inclusive (see its
         * KDoc) so the exclusive [TextRange] end is `colEnd` itself (not
         * `colEnd + 1`) when expressed 0-based. No [RtlumeLintViolation.colEnd]
         * means "mark a single character" (M3c spec 2).
         *
         * verible counts `col`/`colEnd` in Unicode codepoints (M3c 第 1 輪冷讀
         * item 2), not UTF-16 code units - a non-BMP character (e.g. an
         * emoji) earlier on the line makes those two diverge by one per such
         * character, so a codepoint column can't be used as a UTF-16
         * [Document] offset directly; [codepointIndexToUtf16Offset] does that
         * conversion against the actual line text.
         */
        internal fun toTextRange(document: Document, violation: RtlumeLintViolation): TextRange? {
            val lineIndex = violation.line - 1
            if (lineIndex < 0 || lineIndex >= document.lineCount) return null

            val lineStart = document.getLineStartOffset(lineIndex)
            val lineEnd = document.getLineEndOffset(lineIndex)
            if (lineStart > lineEnd) return null
            val lineText = document.charsSequence.subSequence(lineStart, lineEnd)

            val startOffset =
                (lineStart + codepointIndexToUtf16Offset(lineText, violation.col - 1)).coerceIn(lineStart, lineEnd)
            val endCol = violation.colEnd ?: violation.col
            val endOffset =
                (lineStart + codepointIndexToUtf16Offset(lineText, endCol)).coerceAtMost(lineEnd).coerceAtLeast(startOffset + 1)
            return TextRange(startOffset, endOffset)
        }

        /**
         * Walks [lineText] [codepointIndex] Unicode codepoints in from the
         * start and returns the corresponding UTF-16 offset (each non-BMP
         * codepoint consumes 2 UTF-16 code units via a surrogate pair but
         * counts as 1 codepoint). Clamped to [lineText]'s length if
         * [codepointIndex] runs past the end (violation from stale/mismatched
         * text - same "don't crash, just clamp" spirit as [toTextRange]'s
         * `coerceIn`/`coerceAtMost` above).
         */
        internal fun codepointIndexToUtf16Offset(lineText: CharSequence, codepointIndex: Int): Int {
            var utf16Offset = 0
            var remaining = codepointIndex
            while (remaining > 0 && utf16Offset < lineText.length) {
                utf16Offset += Character.charCount(Character.codePointAt(lineText, utf16Offset))
                remaining--
            }
            return utf16Offset
        }
    }
}
