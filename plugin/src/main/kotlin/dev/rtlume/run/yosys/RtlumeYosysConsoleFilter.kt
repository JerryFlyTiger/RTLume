package dev.rtlume.run.yosys

import com.intellij.execution.filters.Filter
import com.intellij.execution.filters.LazyFileHyperlinkInfo
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import dev.rtlume.lang.isRtlumeFileType
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Turns yosys `path:line` locations into clickable links (PLAN.md M20). Like
 * [dev.rtlume.run.verilator.RtlumeVerilatorConsoleFilter] it is added only to
 * this run's own console.
 *
 * Linked locations (yosys 0.70+post, checked by running it; a line may hold
 * several, all are linked):
 * - line start: `path:line: ERROR: ...` and `path:line: Warning: ...`
 *   (link `path:line`, column 0: yosys prints no column there);
 * - `... at path:L.C-L.C` and `source: path:L.C-L.C` (the link covers the whole
 *   `path:L.C-L.C` and goes to the start of the range; C is 1-based in yosys
 *   and passed on 0-based).
 * Not linked: internal ids such as `$proc$loop.sv:7$3` and `$or$loop.sv:4$2`
 * (no `at ` / `source: ` in front, and they have no `.C-L.C` range), and paths
 * without a registered RTLume file type. A relative path is read against
 * [workingDirectory] (the yosys working directory); an absolute one must be a
 * regular file.
 */
class RtlumeYosysConsoleFilter(
    private val project: Project,
    private val workingDirectory: String,
) : Filter {

    override fun applyFilter(line: String, entireLength: Int): Filter.Result? {
        val lineStart = entireLength - line.length
        val items = mutableListOf<Filter.ResultItem>()

        LINE_START.find(line)?.let { match ->
            link(match, lineStart, column = 0)?.let { items += it }
        }
        for (match in RANGE.findAll(line)) {
            link(match, lineStart, column = match.groups["col"]?.value?.toIntOrNull()?.let { it - 1 } ?: 0)
                ?.let { items += it }
        }
        if (items.isEmpty()) return null
        return Filter.Result(items.sortedBy { it.highlightStartOffset })
    }

    private fun link(match: MatchResult, lineStart: Int, column: Int): Filter.ResultItem? {
        val pathGroup = match.groups["path"] ?: return null
        val locGroup = match.groups["loc"] ?: return null
        val lineNumber = match.groups["ln"]?.value?.toIntOrNull() ?: return null
        val fileType = FileTypeManager.getInstance().getFileTypeByFileName(pathGroup.value)
        if (!isRtlumeFileType(fileType)) return null
        val resolved = resolve(pathGroup.value) ?: return null
        return Filter.ResultItem(
            lineStart + pathGroup.range.first,
            lineStart + locGroup.range.last + 1,
            LazyFileHyperlinkInfo(project, resolved.toString(), (lineNumber - 1).coerceAtLeast(0), column.coerceAtLeast(0)),
        )
    }

    private fun resolve(text: String): Path? {
        val path = try {
            Path.of(text)
        } catch (_: InvalidPathException) {
            return null
        }
        if (path.isAbsolute) return path.takeIf { Files.isRegularFile(it) }
        return Path.of(workingDirectory).resolve(path).takeIf { Files.isRegularFile(it) }
    }

    companion object {
        private val LINE_START = Regex("""^(?<loc>(?<path>[^$].*?):(?<ln>\d+)): (?:ERROR|Warning):""")

        /** `at ` / `source: ` then `path:L.C-L.C`; the path may not start with `$`. */
        private val RANGE = Regex(
            """(?:\bat |\bsource: )(?<loc>(?<path>[^$\s].*?):(?<ln>\d+)\.(?<col>\d+)-\d+\.\d+)""",
        )
    }
}
