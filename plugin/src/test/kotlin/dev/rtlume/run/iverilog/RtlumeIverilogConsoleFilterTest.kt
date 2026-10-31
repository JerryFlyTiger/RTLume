package dev.rtlume.run.iverilog

import dev.rtlume.RtlumePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path

/**
 * Pure-ish filter tests (PLAN.md §4 M5b spec 6's "filter 對上面每種格式、絕對與
 * 相對路徑、不該匹配的行"): a light platform fixture only because
 * [RtlumeIverilogConsoleFilter] needs a [com.intellij.openapi.project.Project]
 * to build [com.intellij.execution.filters.LazyFileHyperlinkInfo].
 */
class RtlumeIverilogConsoleFilterTest : RtlumePlatformTestCase() {

    private val tempDirs = mutableListOf<Path>()

    override fun tearDown() {
        var failure: Throwable? = null
        try {
            for (dir in tempDirs) {
                if (!dir.toFile().deleteRecursively() || Files.exists(dir)) {
                    failure = AssertionError("couldn't delete $dir")
                }
            }
        } finally {
            try {
                super.tearDown()
            } catch (t: Throwable) {
                failure?.addSuppressed(t) ?: run { failure = t }
            }
        }
        failure?.let { throw it }
    }

    private fun newTempDir(prefix: String): Path = Files.createTempDirectory(prefix).also { tempDirs.add(it) }

    private fun filter(workingDirectory: String) = RtlumeIverilogConsoleFilter(project, workingDirectory)

    private fun existingFile(name: String): String {
        val dir = newTempDir("rtlume-filter-test")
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
        val dir = newTempDir("rtlume-filter-relative-test")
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

    /** Reads a (possibly private/inherited) field by name; the platform exposes no getter for these. */
    private fun fieldValue(target: Any, vararg names: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            for (n in names) {
                val f = c.declaredFields.firstOrNull { it.name == n } ?: continue
                f.isAccessible = true
                return f.get(target)
            }
            c = c.superclass
        }
        return null
    }

    private fun realOutputDir() = newTempDir("rtlume-filter-real").also { dir ->
        for (n in listOf("bad.sv", "bad2.sv", "sem.sv", "tb.sv")) Files.writeString(dir.resolve(n), "")
    }

    // Real iverilog 13.0 / vvp output samples (paths relative to cwd).
    fun testRealIverilog13LinesGetLinks() {
        val dir = realOutputDir()
        val cases = listOf(
            "bad.sv:2: syntax error" to ("bad.sv" to 2),
            "bad2.sv:6: Include file nonexist.svh not found" to ("bad2.sv" to 6),
            "sem.sv:4: error: Unknown module type: foo" to ("sem.sv" to 4),
            "ERROR: tb.sv:8: bad thing 5" to ("tb.sv" to 8),
            "FATAL: tb.sv:12: fatal thing" to ("tb.sv" to 12),
            "ERROR: tb.sv:11: assert failed" to ("tb.sv" to 11),
            "WARNING: tb.sv:9: warn thing" to ("tb.sv" to 9),
            "INFO: tb.sv:10: info thing" to ("tb.sv" to 10),
        )
        for ((text, expected) in cases) {
            val line = "$text\n"
            val offset = 100
            val result = filter(dir.toString()).applyFilter(line, offset + line.length)
            assertNotNull(text, result)
            val item = result!!.resultItems.single()
            val lineStart = offset
            // The link spans the whole match from column 0, including any `ERROR: ` style prefix.
            assertEquals(text, lineStart, item.highlightStartOffset)
            assertTrue(text, item.highlightEndOffset <= lineStart + line.length)
            assertEquals(text, lineStart + text.indexOf("${expected.first}:${expected.second}:") + "${expected.first}:${expected.second}:".length, item.highlightEndOffset)
            val info = item.hyperlinkInfo!!
            // The path is held only in a private lazy lambda (not readable); it can only have resolved
            // into [dir] because the file exists nowhere else. documentLine is the 0-based line.
            assertEquals(text, expected.second - 1, fieldValue(info, "documentLine"))
        }
    }

    fun testRealVvpNonLocationLinesGetNoLink() {
        val dir = realOutputDir()
        for (text in listOf(
            "       Time: 1000  Scope: tb",
            "2 error(s) during elaboration.",
            "*** These modules were missing:",
            "        foo referenced 1 times.",
        )) {
            val line = "$text\n"
            assertNull(text, filter(dir.toString()).applyFilter(line, line.length))
        }
    }
}
