package dev.rtlume.run.cocotb

import com.intellij.execution.filters.Filter
import com.intellij.execution.filters.LazyFileHyperlinkInfo
import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Turns Python traceback locations `File "<path>", line <N>` into clickable
 * links (PLAN.md M22). Added to the cocotb run's own console only.
 *
 * Frames inside an ExceptionGroup traceback (`  |   File "..."`) are linked too.
 *
 * The link covers the path between the quotes. Only absolute paths that are
 * regular files are linked, whatever the extension (cocotb's own files too);
 * `<frozen ...>` pseudo paths and relative paths are not.
 */
class RtlumeCocotbConsoleFilter(private val project: Project) : Filter {

    override fun applyFilter(line: String, entireLength: Int): Filter.Result? {
        val match = LOCATION.find(line) ?: return null
        val pathGroup = match.groups["path"] ?: return null
        val lineNumber = match.groups["ln"]?.value?.toIntOrNull() ?: return null
        val path = try {
            Path.of(pathGroup.value)
        } catch (_: InvalidPathException) {
            return null
        }
        if (!path.isAbsolute || !Files.isRegularFile(path)) return null
        val lineStart = entireLength - line.length
        val item = Filter.ResultItem(
            lineStart + pathGroup.range.first,
            lineStart + pathGroup.range.last + 1,
            LazyFileHyperlinkInfo(project, path.toString(), (lineNumber - 1).coerceAtLeast(0), 0),
        )
        return Filter.Result(listOf(item))
    }

    companion object {
        private val LOCATION = Regex("""^[\s|]*File "(?<path>[^"]+)", line (?<ln>\d+)""")
    }
}
