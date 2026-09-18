package dev.rtlume.run.iverilog

import dev.rtlume.RtlumePlatformTestCase
import java.nio.file.Files

/**
 * Pure-ish filter tests (PLAN.md §4 M5b spec 6's "filter 對上面每種格式、絕對與
 * 相對路徑、不該匹配的行"): a light platform fixture only because
 * [RtlumeIverilogConsoleFilter] needs a [com.intellij.openapi.project.Project]
 * to build [com.intellij.execution.filters.LazyFileHyperlinkInfo].
 */
class RtlumeIverilogConsoleFilterTest : RtlumePlatformTestCase() {

    private fun filter(workingDirectory: String) = RtlumeIverilogConsoleFilter(project, workingDirectory)

    private fun existingFile(name: String): String {
        val dir = Files.createTempDirectory("rtlume-filter-test")
        val file = dir.resolve(name)
        Files.writeString(file, "")
        return file.toString()
    }

    fun testIverilogErrorLineWithAbsolutePath() {
        val path = existingFile("tb.sv")
        val line = "$path:12: error: something bad\n"
        val result = filter("/tmp").applyFilter(line, line.length)
        assertNotNull(result)
        assertNotNull(result!!.firstHyperlinkInfo)
    }

    fun testIverilogWarningLine() {
        val path = existingFile("tb.sv")
        val line = "$path:5: warning: unused\n"
        assertNotNull(filter("/tmp").applyFilter(line, line.length))
    }

    fun testIverilogSyntaxErrorLine() {
        val path = existingFile("tb.sv")
        val line = "$path:7: syntax error\n"
        assertNotNull(filter("/tmp").applyFilter(line, line.length))
    }

    fun testIverilogIncludeFileNotFoundLine() {
        val path = existingFile("tb.sv")
        val line = "$path:1: Include file missing.svh not found\n"
        assertNotNull(filter("/tmp").applyFilter(line, line.length))
    }

    fun testVvpErrorLine() {
        val path = existingFile("tb.sv")
        val line = "ERROR: $path:20: some vvp error\n"
        assertNotNull(filter("/tmp").applyFilter(line, line.length))
    }

    fun testVvpFatalLine() {
        val path = existingFile("tb.sv")
        val line = "FATAL: $path:21: fatal error\n"
        assertNotNull(filter("/tmp").applyFilter(line, line.length))
    }

    fun testVvpFinishLine() {
        val path = existingFile("tb.sv")
        val line = "$path:30: \$finish called at 100 (1s)\n"
        assertNotNull(filter("/tmp").applyFilter(line, line.length))
    }

    fun testRelativePathResolvedAgainstWorkingDirectory() {
        val dir = Files.createTempDirectory("rtlume-filter-relative-test")
        val file = dir.resolve("tb.sv")
        Files.writeString(file, "")
        val line = "tb.sv:12: error: something bad\n"
        val result = filter(dir.toString()).applyFilter(line, line.length)
        assertNotNull(result)
    }

    fun testNonexistentFileGetsNoLink() {
        val line = "/no/such/file/tb.sv:12: error: something bad\n"
        assertNull(filter("/tmp").applyFilter(line, line.length))
    }

    fun testNonMatchingLineIsIgnored() {
        val line = "just some regular simulation output\n"
        assertNull(filter("/tmp").applyFilter(line, line.length))
    }

    fun testLineWithoutColonLineNumberIsIgnored() {
        val path = existingFile("tb.sv")
        val line = "$path: error: no line number here\n"
        assertNull(filter("/tmp").applyFilter(line, line.length))
    }

    fun testDisplayTextThatLooksLikeAPathToAnExistingNonRtlumeFileIsIgnored() {
        val path = existingFile("a")
        val line = "$path:1: something\n"
        assertNull(filter("/tmp").applyFilter(line, line.length))
    }
}
