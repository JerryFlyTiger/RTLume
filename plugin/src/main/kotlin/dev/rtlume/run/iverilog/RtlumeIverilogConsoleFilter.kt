package dev.rtlume.run.iverilog

import com.intellij.execution.filters.Filter
import com.intellij.execution.filters.LazyFileHyperlinkInfo
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import dev.rtlume.lang.isRtlumeFileType
import java.nio.file.Files
import java.nio.file.Path

/**
 * Turns iverilog/vvp `path:line:` output into clickable links (PLAN.md §4
 * M5b spec 5). Registered only on this run's own console via
 * `TextConsoleBuilder.filters` - never as a global `ConsoleFilterProvider`,
 * which would apply to every console in the IDE (PLAN.md §4 M5 開工前偵察 1).
 *
 * Covers both dialects (M5 開工前偵察 2):
 * - iverilog (stderr): `path:line: error|warning|syntax error|Include file ... not found`.
 * - vvp (stdout): `ERROR: path:line:`, `FATAL: path:line:`, `WARNING: path:line:`
 *   (`$warning`), `INFO: path:line:` (`$info`), `path:line: $finish called at ...`.
 *
 * `RegexpFilter`'s `$FILE_PATH$` only matches absolute paths
 * (`RegexpFilter.java:31`), but both tools emit paths relative to
 * [workingDirectory] - so paths are resolved against it here first, and
 * [LazyFileHyperlinkInfo] (which does not resolve relative paths itself,
 * `LazyFileHyperlinkInfo.kt:22-29`) is always given an absolute path.
 * A line whose path doesn't exist on disk gets no link, per spec 5.
 *
 * Only paths whose extension resolves to a registered RTLume file type
 * (PLAN.md §4 M5b 第 1/2 輪冷讀 item 5/3 - reusing [isRtlumeFileType] instead
 * of a private extension list, so this and `FileTypes.kt`'s "single source
 * of truth" don't drift) are considered: "exists on disk" alone is a
 * false-positive magnet - e.g. `$display("a:1: something")` becomes a link
 * whenever a file literally named `a` happens to exist in [workingDirectory].
 */
class RtlumeIverilogConsoleFilter(private val project: Project, private val workingDirectory: String) : Filter {

    override fun applyFilter(line: String, entireLength: Int): Filter.Result? {
        val match = LINE_PATTERN.find(line) ?: return null
        val pathGroup = match.groups["path"] ?: return null
        val lineNumber = match.groups["ln"]?.value?.toIntOrNull() ?: return null

        val fileType = FileTypeManager.getInstance().getFileTypeByFileName(pathGroup.value)
        if (!isRtlumeFileType(fileType)) return null

        val resolved = Path.of(pathGroup.value).let { if (it.isAbsolute) it else Path.of(workingDirectory).resolve(it) }
        if (!Files.isRegularFile(resolved)) return null

        val lineStart = entireLength - line.length
        val start = lineStart + match.range.first
        val end = lineStart + match.range.last + 1
        val hyperlinkInfo = LazyFileHyperlinkInfo(project, resolved.toString(), lineNumber - 1, 0)
        return Filter.Result(start, end, hyperlinkInfo)
    }

    companion object {
        /**
         * An optional `ERROR: `/`FATAL: `/`WARNING: `/`INFO: ` prefix (vvp's
         * four severity prefixes), then `path:line:` - that shape alone is
         * common to all message forms from the spec's two dialects
         * (iverilog's `error|warning|syntax error|Include file ... not
         * found`, vvp's four prefixes and `$finish called at ...`), so the trailing text after `path:line:` doesn't
         * need to be matched to build a link.
         */
        private val LINE_PATTERN = Regex("""^(?:(?:ERROR|FATAL|WARNING|INFO): )?(?<path>.+?):(?<ln>\d+):""")
    }
}
