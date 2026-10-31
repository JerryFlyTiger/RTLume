package dev.rtlume.run.verilator

import com.intellij.execution.filters.Filter
import dev.rtlume.RtlumePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path

/**
 * Filter tests for [RtlumeVerilatorConsoleFilter]. The line shapes are real
 * verilator 5.052 output (build errors on stderr, simulation messages on stdout).
 */
class RtlumeVerilatorConsoleFilterTest : RtlumePlatformTestCase() {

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

    private fun filter(workingDirectory: String, inputs: List<Path> = emptyList()) =
        RtlumeVerilatorConsoleFilter(project, workingDirectory) { inputs }

    private fun newDir(): Path = Files.createTempDirectory("rtlume-vl-filter-test").also { tempDirs.add(it) }

    private fun touch(dir: Path, name: String): Path {
        val file = dir.resolve(name)
        Files.createDirectories(file.parent)
        Files.writeString(file, "")
        return file
    }

    private fun fieldValue(target: Any, name: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            val f = c.declaredFields.firstOrNull { it.name == name }
            if (f != null) {
                f.isAccessible = true
                return f.get(target)
            }
            c = c.superclass
        }
        throw AssertionError("no field $name in ${target.javaClass}: " + generateSequence<Class<*>>(target.javaClass) { it.superclass }.flatMap { it.declaredFields.map { f -> f.name } }.toList())
    }

    /** Applies [f] to [text] at a fake offset and checks span, 0-based line and column of the one link. */
    private fun assertLink(f: RtlumeVerilatorConsoleFilter, text: String, linked: String, line0: Int, column0: Int) {
        val line = "$text\n"
        val offset = 100
        val result: Filter.Result? = f.applyFilter(line, offset + line.length)
        assertNotNull(text, result)
        val item = result!!.resultItems.single()
        val startInLine = text.indexOf(linked)
        assertTrue(text, startInLine >= 0)
        assertEquals(text, offset + startInLine, item.highlightStartOffset)
        assertEquals(text, offset + startInLine + linked.length, item.highlightEndOffset)
        val info = item.hyperlinkInfo!!
        assertEquals(text, line0, fieldValue(info, "documentLine"))
        assertEquals(text, column0, fieldValue(info, "documentColumn"))
    }

    private fun linkedPath(result: Filter.Result): String? {
        val info = result.resultItems.single().hyperlinkInfo as com.intellij.execution.filters.FileHyperlinkInfo
        return info.descriptor?.file?.toNioPath()?.toRealPath()?.toString()
    }

    private fun apply(f: RtlumeVerilatorConsoleFilter, line: String): Filter.Result? = f.applyFilter(line, 100 + line.length)

    private fun assertNoLink(f: RtlumeVerilatorConsoleFilter, text: String) {
        val line = "$text\n"
        assertNull(text, f.applyFilter(line, line.length))
    }

    fun testBuildErrorWithColumn() {
        val dir = newDir()
        val file = touch(dir, "sub/bad.sv")
        val f = filter(dir.toString())
        assertLink(f, "%Error: $file:2:14: syntax error, unexpected ';'", "$file:2:14", 1, 13)
    }

    fun testBuildErrorWithCode() {
        val dir = newDir()
        touch(dir, "sub/bad2.sv")
        assertLink(
            filter(dir.toString()),
            "%Error-MODMISSING: sub/bad2.sv:2:3: Cannot find file containing module: 'foo'",
            "sub/bad2.sv:2:3",
            1,
            2,
        )
    }

    fun testBuildWarningWithCode() {
        val dir = newDir()
        touch(dir, "sub/tb.sv")
        assertLink(
            filter(dir.toString()),
            "%Warning-WIDTHTRUNC: sub/tb.sv:6:7: Operator ASSIGN expects 4 bits",
            "sub/tb.sv:6:7",
            5,
            6,
        )
    }

    fun testRuntimeFatalFileNameOnlyWithoutColumn() {
        val dir = newDir()
        val file = touch(dir, "src/fat.sv")
        assertLink(
            filter(dir.toString(), listOf(file)),
            "[0] %Fatal: fat.sv:2: Assertion failed in fat: fat here",
            "fat.sv:2",
            1,
            0,
        )
    }

    fun testRuntimeErrorAndWarningFileNameOnly() {
        val dir = newDir()
        val file = touch(dir, "src/tb.sv")
        val f = filter(dir.toString(), listOf(file))
        assertLink(f, "[0] %Error: tb.sv:8: Assertion failed in tb: err here", "tb.sv:8", 7, 0)
        assertLink(f, "[1200] %Warning: tb.sv:7: tb: warn here", "tb.sv:7", 6, 0)
    }

    fun testStopLineWithPassedPath() {
        val dir = newDir()
        val file = touch(dir, "sub/tb.sv")
        assertLink(filter(dir.toString()), "%Error: sub/tb.sv:8: Verilog \$stop", "sub/tb.sv:8", 7, 0)
        assertLink(filter("/nonexistent"), "%Error: $file:8: Verilog \$stop", "$file:8", 7, 0)
    }

    fun testFinishLine() {
        val dir = newDir()
        val file = touch(dir, "fin.sv")
        assertLink(filter(dir.toString()), "- $file:2: Verilog \$finish", "$file:2", 1, 0)
    }

    fun testInfoLine() {
        val dir = newDir()
        touch(dir, "sub/tb.sv")
        assertLink(
            filter(dir.toString()),
            "-Info: sub/tb.sv:5: \$dumpvar ignored, as Verilated without --trace",
            "sub/tb.sv:5",
            4,
            0,
        )
    }

    fun testAbsoluteRelativeAndBareNameResolution() {
        val dir = newDir()
        val file = touch(dir, "sub/a.sv")
        // absolute, whatever the working directory
        assertNotNull(apply(filter("/nonexistent"), "%Error: $file:1: x\n"))
        // relative to the working directory
        assertNotNull(apply(filter(dir.toString()), "%Error: sub/a.sv:1: x\n"))
        // bare name, found only through the input files
        assertNull(apply(filter(dir.toString()), "[0] %Error: a.sv:1: x\n"))
        assertNotNull(filter(dir.toString(), listOf(file)).applyFilter("[0] %Error: a.sv:1: x\n", 100))
        // a relative path with a directory part is only resolved against the working directory
        assertNull(apply(filter("/nonexistent", listOf(file)), "%Error: other/a.sv:1: x\n"))
    }

    fun testBareNameResolvesRelativeInputAgainstWorkingDirectory() {
        val dir = newDir()
        touch(dir, "sub/a.sv")
        val f = filter(dir.toString(), listOf(Path.of("sub/a.sv")))
        assertNotNull(apply(f, "[0] %Error: a.sv:1: x\n"))
    }

    fun testBareNameWithTwoInputsOfSameNameGetsNoLink() {
        val dir = newDir()
        val one = touch(dir, "one/a.sv")
        val two = touch(dir, "two/a.sv")
        assertNoLink(filter(dir.toString(), listOf(one, two)), "[0] %Error: a.sv:1: x")
    }

    /** Several same-name inputs are ambiguous; like no match, that falls back to the working directory. */
    fun testSeveralSameNameInputsFallBackToWorkingDirectoryFile() {
        val dir = newDir()
        val one = touch(dir, "one/a.sv")
        val two = touch(dir, "two/a.sv")
        val inWorkDir = touch(dir, "a.sv")
        val result = apply(filter(dir.toString(), listOf(one, two)), "[0] %Error: a.sv:2: x\n")
        assertNotNull(result)
        assertEquals(inWorkDir.toRealPath().toString(), linkedPath(result!!))
    }

    fun testBareNameListedTwiceStillLinks() {
        val dir = newDir()
        val one = touch(dir, "one/a.sv")
        assertNotNull(filter(dir.toString(), listOf(one, one)).applyFilter("[0] %Error: a.sv:1: x\n", 100))
    }

    fun testBareNameWithNoMatchingInputGetsNoLink() {
        val dir = newDir()
        val other = touch(dir, "one/b.sv")
        assertNoLink(filter(dir.toString(), listOf(other)), "[0] %Error: a.sv:1: x")
        assertNoLink(filter(dir.toString()), "[0] %Error: a.sv:1: x")
    }

    fun testInputFilesAreReadPerLine() {
        val dir = newDir()
        val file = touch(dir, "src/a.sv")
        var inputs: List<Path> = emptyList()
        val f = RtlumeVerilatorConsoleFilter(project, dir.toString()) { inputs }
        assertNoLink(f, "[0] %Error: a.sv:1: x")
        inputs = listOf(file)
        assertNotNull(apply(f, "[0] %Error: a.sv:1: x\n"))
    }

    fun testNonRtlumeFilesGetNoLink() {
        val dir = newDir()
        val cpp = touch(dir, "shim.cpp")
        val header = touch(dir, "shim.h")
        val f = filter(dir.toString(), listOf(cpp, header))
        assertNoLink(f, "%Error: $cpp:3:5: expected ';'")
        assertNoLink(f, "%Error: $header:3:5: expected ';'")
        assertNoLink(f, "[0] %Error: shim.cpp:3: x")
    }

    fun testUnrelatedLinesGetNoLink() {
        val dir = newDir()
        val file = touch(dir, "tb.sv")
        val f = filter(dir.toString(), listOf(file))
        for (text in listOf(
            "hello from \$display",
            "tb.sv:3: plain message",
            "$file:3: error: iverilog style",
            "%Error: Exiting due to 2 warning(s)",
            "Aborting...",
            "- Verilator: \$finish at 0s; walltime 0.000 s; speed 0.000 s/s",
            "- S i m u l a t i o n   R e p o r t: Verilator 5.052 2026-09-05",
            "%Error: $file: no line number",
        )) {
            assertNoLink(f, text)
        }
    }

    fun testNonexistentFileGetsNoLink() {
        assertNoLink(filter("/tmp"), "%Error: /no/such/dir/tb.sv:3:5: x")
        assertNoLink(filter("/tmp"), "%Error: no/such/tb.sv:3:5: x")
    }

    fun testInfoLineWithTimePrefix() {
        val dir = newDir()
        val file = touch(dir, "src/tb.sv")
        assertLink(
            filter(dir.toString(), listOf(file)),
            "[0] -Info: tb.sv:3: \$info message",
            "tb.sv:3",
            2,
            0,
        )
    }

    fun testPathWithSpacesLinks() {
        val dir = newDir()
        touch(dir, "my dir/tb.sv")
        assertLink(
            filter(dir.toString()),
            "%Error: my dir/tb.sv:1:2: msg",
            "my dir/tb.sv:1:2",
            0,
            1,
        )
    }

    fun testMarkerNotAtLineStartGetsNoLink() {
        val dir = newDir()
        val file = touch(dir, "sub/tb.sv")
        val f = filter(dir.toString(), listOf(file))
        assertNoLink(f, "note %Error: sub/tb.sv:1:1: msg")
        assertNoLink(f, "x [0] %Error: tb.sv:1: msg")
    }

    fun testInputListWithMissingSameNameFileStillLinksTheExistingOne() {
        val dir = newDir()
        val ghost = dir.resolve("ghost/tb.sv") // never created
        val real = touch(dir, "real/tb.sv")
        assertLink(filter(dir.toString(), listOf(ghost, real)), "[0] %Error: tb.sv:4: x", "tb.sv:4", 3, 0)
    }

    fun testColumnZeroGivesColumnZero() {
        val dir = newDir()
        touch(dir, "sub/tb.sv")
        assertLink(filter(dir.toString()), "%Error: sub/tb.sv:3:0: msg", "sub/tb.sv:3:0", 2, 0)
    }

    fun testLineZeroGivesLineZero() {
        val dir = newDir()
        touch(dir, "sub/tb.sv")
        assertLink(filter(dir.toString()), "%Error: sub/tb.sv:0: msg", "sub/tb.sv:0", 0, 0)
    }

    fun testEquivalentInputSpellingsAreOneCandidate() {
        val dir = newDir()
        val real = touch(dir, "sub/tb.sv")
        Files.createDirectories(dir.resolve("a"))
        val detour = dir.resolve("a/../sub/tb.sv")
        assertLink(filter(dir.toString(), listOf(real, detour)), "[0] %Error: tb.sv:2: x", "tb.sv:2", 1, 0)
    }

    fun testPathThatCannotBeParsedGetsNoLinkAndNoException() {
        val dir = newDir()
        assertNoLink(filter(dir.toString()), "%Error: a\u0000b.sv:1:1: msg")
    }

    fun testLineNumberBeyondIntGetsNoLinkAndNoException() {
        val dir = newDir()
        touch(dir, "sub/tb.sv")
        assertNoLink(filter(dir.toString()), "%Error: sub/tb.sv:99999999999: msg")
    }

    /** Unlike the line number, an unreadable column only drops the column: the link goes to the line. */
    fun testColumnBeyondIntLinksToTheLine() {
        val dir = newDir()
        touch(dir, "sub/tb.sv")
        assertLink(filter(dir.toString()), "%Error: sub/tb.sv:3:99999999999: msg", "sub/tb.sv:3:99999999999", 2, 0)
    }

    fun testDirectoryNamedLikeSourceGetsNoLink() {
        val dir = newDir()
        Files.createDirectories(dir.resolve("x.sv"))
        Files.createDirectories(dir.resolve("sub/y.sv"))
        val f = filter(dir.toString())
        assertNoLink(f, "%Error: x.sv:1:1: msg")
        assertNoLink(f, "%Error: sub/y.sv:1:1: msg")
        assertNoLink(f, "%Error: ${dir.resolve("x.sv")}:1:1: msg")
    }

    fun testBareNameInputFileWinsOverWorkingDirectoryFile() {
        val dir = newDir()
        touch(dir, "tb.sv") // decoy in the working directory
        val input = touch(dir, "src/tb.sv")
        val f = RtlumeVerilatorConsoleFilter(project, dir.toString()) { listOf(input) }
        val result = apply(f, "[0] %Error: tb.sv:2: x\n")!!
        assertEquals(input.toRealPath().toString(), linkedPath(result))
    }

    fun testBareNameFallsBackToWorkingDirectoryWhenNoInputMatches() {
        val dir = newDir()
        val inWorkDir = touch(dir, "tb.sv")
        val other = touch(dir, "src/other.sv")
        val f = RtlumeVerilatorConsoleFilter(project, dir.toString()) { listOf(other) }
        val result = apply(f, "[0] %Error: tb.sv:2: x\n")!!
        assertEquals(inWorkDir.toRealPath().toString(), linkedPath(result))
    }
}
