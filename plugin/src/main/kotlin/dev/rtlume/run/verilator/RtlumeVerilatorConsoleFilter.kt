package dev.rtlume.run.verilator

import com.intellij.execution.filters.Filter
import com.intellij.execution.filters.LazyFileHyperlinkInfo
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import dev.rtlume.lang.isRtlumeFileType
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Turns verilator `path:line[:col]:` output into clickable links (PLAN.md M16
 * D7). Like [dev.rtlume.run.iverilog.RtlumeIverilogConsoleFilter] it is added
 * only to this run's own console, never as a global `ConsoleFilterProvider`.
 *
 * Recognised lines (verilator 5.052, checked by running it):
 * - build, stderr: `%Error: p:l:c: msg`, `%Error-CODE: p:l:c: msg`,
 *   `%Warning-CODE: p:l:c: msg`. The path is as passed on the command line.
 * - run, stdout: `[t] %Fatal|%Error|%Warning: file.sv:l: msg` (file name only,
 *   no directory, no column), `%Error: <path>:l: Verilog $stop`,
 *   `- <path>:l: Verilog $finish`, `-Info: <path>:l: ...`.
 *
 * The link covers `path:line[:col]` only. A column is 1-based in verilator;
 * it is passed on as a 0-based one. Without a column the link goes to the line.
 *
 * Path resolution order:
 * - absolute: linked if it is a regular file;
 * - bare file name (no `/`): first the one file of that name among [inputFiles];
 *   only when that gives zero or several matches, against [workingDirectory];
 * - relative path with a `/`: against [workingDirectory] only.
 * A bare name comes from the run-time messages, which print only the basename,
 * so reading it relative to the working directory has no basis in the message;
 * the input files are the better evidence. [inputFiles] is a supplier because
 * the run's filelist is only loaded in `startProcess`, after this filter is
 * created.
 * Only paths of a registered RTLume file type are linked.
 */
class RtlumeVerilatorConsoleFilter(
    private val project: Project,
    private val workingDirectory: String,
    private val inputFiles: () -> Collection<Path>,
) : Filter {

    override fun applyFilter(line: String, entireLength: Int): Filter.Result? {
        val match = LINE_PATTERN.find(line) ?: return null
        val pathGroup = match.groups["path"] ?: return null
        val lineNumber = match.groups["ln"]?.value?.toIntOrNull() ?: return null
        val column = match.groups["col"]?.value?.toIntOrNull()

        val fileType = FileTypeManager.getInstance().getFileTypeByFileName(pathGroup.value)
        if (!isRtlumeFileType(fileType)) return null

        val resolved = resolve(pathGroup.value) ?: return null

        val lineStart = entireLength - line.length
        val end = lineStart + (match.groups["loc"]?.range?.last ?: return null) + 1
        val start = lineStart + pathGroup.range.first
        val hyperlinkInfo = LazyFileHyperlinkInfo(
            project,
            resolved.toString(),
            (lineNumber - 1).coerceAtLeast(0),
            if (column != null && column > 0) column - 1 else 0,
        )
        return Filter.Result(start, end, hyperlinkInfo)
    }

    private fun resolve(text: String): Path? {
        val path = try {
            Path.of(text)
        } catch (_: InvalidPathException) {
            return null
        }
        if (path.isAbsolute) return path.takeIf { Files.isRegularFile(it) }

        val workDir = Path.of(workingDirectory)
        // `'/' !in text` only skips the input-file scan for a path with a directory part;
        // that scan could not match one anyway (a file name never contains '/'), so
        // it saves resolving every input file and does not change the result.
        if ('/' !in text) {
            val candidates = inputFiles()
                .map { (if (it.isAbsolute) it else workDir.resolve(it)).normalize() }
                .filter { it.fileName?.toString() == text && Files.isRegularFile(it) }
                .distinct()
            candidates.singleOrNull()?.let { return it }
        }
        return workDir.resolve(path).takeIf { Files.isRegularFile(it) }
    }

    companion object {
        /**
         * Optional `[time] ` prefix, then one of the severity/info markers, then
         * `path:line` and an optional `:col`, then `:`. The text after it is not
         * needed to build a link.
         */
        private val LINE_PATTERN = Regex(
            """^(?:\[[^\]]*] )?(?:%(?:Error|Warning|Fatal)(?:-\w+)?: |-Info: |- )""" +
                """(?<loc>(?<path>.+?):(?<ln>\d+)(?::(?<col>\d+))?):""",
        )
    }
}
