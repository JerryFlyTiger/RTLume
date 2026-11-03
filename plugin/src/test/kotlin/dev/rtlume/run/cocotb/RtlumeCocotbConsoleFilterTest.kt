package dev.rtlume.run.cocotb

import com.intellij.execution.filters.LazyFileHyperlinkInfo
import dev.rtlume.RtlumePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path

/** Filter tests for [RtlumeCocotbConsoleFilter]; the files named are created in a temp directory. */
class RtlumeCocotbConsoleFilterTest : RtlumePlatformTestCase() {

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

    private fun newDir(): Path = Files.createTempDirectory("rtlume-cocotb-filter-test").also { tempDirs.add(it) }

    private fun touch(dir: Path, name: String): Path {
        val file = dir.resolve(name)
        Files.createDirectories(file.parent)
        Files.writeString(file, "")
        return file
    }

    private fun fieldValue(target: Any, name: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            c.declaredFields.firstOrNull { it.name == name }?.let {
                it.isAccessible = true
                return it.get(target)
            }
            c = c.superclass
        }
        throw AssertionError("no field $name")
    }

    private data class Link(val text: String, val line0: Int, val path: String)

    private fun links(text: String): List<Link> {
        val line = "$text\n"
        val offset = 100
        val result = RtlumeCocotbConsoleFilter(project).applyFilter(line, offset + line.length) ?: return emptyList()
        return result.resultItems.map { item ->
            val info = item.hyperlinkInfo as LazyFileHyperlinkInfo
            Link(
                line.substring(item.highlightStartOffset - offset, item.highlightEndOffset - offset),
                fieldValue(info, "documentLine") as Int,
                info.descriptor?.file?.toNioPath()?.toRealPath()?.toString() ?: "<unresolved>",
            )
        }
    }

    fun testTracebackLineIsLinkedOnThePath() {
        val file = touch(newDir(), "tests/test_dff.py")
        val found = links("""  File "$file", line 17, in fails""")
        assertEquals(listOf(Link(file.toString(), 16, file.toRealPath().toString())), found)
    }

    fun testIndentedLikeInsideTheCocotbLog() {
        val file = touch(newDir(), "t.py")
        val prefix = " ".repeat(56) + "  "
        assertEquals(1, links("""${prefix}File "$file", line 3, in x""").size)
    }

    fun testNonPythonFileIsLinked() {
        val file = touch(newDir(), "site/cocotb/handle.pyx")
        assertEquals(1, links("""  File "$file", line 1, in f""").size)
    }

    fun testRelativePathIsNotLinked() {
        val dir = newDir()
        touch(dir, "rel.py")
        // a relative path that does exist from the JVM working directory must still stay plain
        val existing = Path.of("").toAbsolutePath().relativize(touch(dir, "real.py").toAbsolutePath())
        assertFalse(existing.isAbsolute)
        assertTrue(Files.isRegularFile(existing))
        assertEquals(emptyList<Link>(), links("""  File "$existing", line 1, in f"""))
        assertEquals(emptyList<Link>(), links("""  File "rel.py", line 1, in f"""))
        assertEquals(emptyList<Link>(), links("""  File "./rel.py", line 1, in f"""))
    }

    fun testMissingFileAndPseudoPathAreNotLinked() {
        val dir = newDir()
        assertEquals(emptyList<Link>(), links("""  File "${dir.resolve("gone.py")}", line 1, in f"""))
        assertEquals(emptyList<Link>(), links("""  File "<frozen importlib._bootstrap>", line 1, in f"""))
    }

    fun testFramesInsideExceptionGroupAreLinked() {
        val file = touch(newDir(), "g.py")
        assertEquals(1, links("""  |   File "$file", line 3, in group""").size)
        assertEquals(1, links("""                                                          |   File "$file", line 3, in group""").size)
    }

    fun testLineZeroLinksToTheFirstLine() {
        val file = touch(newDir(), "z.py")
        assertEquals(listOf(Link(file.toString(), 0, file.toRealPath().toString())), links("""  File "$file", line 0, in f"""))
    }

    fun testHugeLineNumberIsNotLinked() {
        val file = touch(newDir(), "h.py")
        assertEquals(emptyList<Link>(), links("""  File "$file", line 99999999999, in f"""))
    }

    fun testInvalidPathAndForeignPathsDoNotThrow() {
        assertEquals(emptyList<Link>(), links("  File \"a\u0000b\", line 1, in f"))
        assertEquals(emptyList<Link>(), links("""  File "C:\x\y.py", line 1, in f"""))
        assertEquals(emptyList<Link>(), links("""  File "", line 1, in f"""))
    }

    fun testDirectoryIsNotLinked() {
        val dir = newDir()
        assertEquals(emptyList<Link>(), links("""  File "$dir", line 1, in f"""))
    }

    fun testOtherLinesAreNotLinked() {
        val file = touch(newDir(), "x.py")
        assertEquals(emptyList<Link>(), links("""AssertionError: File "$file", line 2"""))
        assertEquals(emptyList<Link>(), links("""test_dff.fails failed"""))
    }
}
