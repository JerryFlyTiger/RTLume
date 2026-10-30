package dev.rtlume.run.yosys

import com.intellij.execution.filters.LazyFileHyperlinkInfo
import dev.rtlume.RtlumePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path

/**
 * Filter tests for [RtlumeYosysConsoleFilter]. The fixtures under
 * `resources/yosys/` are real yosys 0.70+post output (see CAPTURE.md); the
 * files they name are created empty in a temp directory.
 */
class RtlumeYosysConsoleFilterTest : RtlumePlatformTestCase() {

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

    private fun newDir(): Path = Files.createTempDirectory("rtlume-yosys-filter-test").also { tempDirs.add(it) }

    private fun touch(dir: Path, name: String): Path {
        val file = dir.resolve(name)
        Files.createDirectories(file.parent)
        Files.writeString(file, "")
        return file
    }

    private fun filter(dir: Path) = RtlumeYosysConsoleFilter(project, dir.toString())

    private fun fixture(name: String): List<String> {
        val stream = javaClass.getResourceAsStream("/yosys/$name.txt") ?: throw AssertionError("no fixture $name")
        return stream.use { String(it.readAllBytes(), Charsets.UTF_8) }.lines()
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

    private data class Link(val text: String, val line0: Int, val column0: Int, val path: String)

    private fun links(f: RtlumeYosysConsoleFilter, text: String): List<Link> {
        val line = "$text\n"
        val offset = 100
        val result = f.applyFilter(line, offset + line.length) ?: return emptyList()
        return result.resultItems.map { item ->
            val info = item.hyperlinkInfo as LazyFileHyperlinkInfo
            Link(
                line.substring(item.highlightStartOffset - offset, item.highlightEndOffset - offset),
                fieldValue(info, "documentLine") as Int,
                fieldValue(info, "documentColumn") as Int,
                info.descriptor?.file?.toNioPath()?.toRealPath()?.toString() ?: "<unresolved>",
            )
        }
    }

    /** All links of every line of fixture [name], keyed by the line text. */
    private fun fixtureLinks(f: RtlumeYosysConsoleFilter, name: String): List<Pair<String, List<Link>>> =
        fixture(name).map { it to links(f, it) }.filter { it.second.isNotEmpty() }

    fun testSyntaxErrorLinksLineStart() {
        val dir = newDir()
        val file = touch(dir, "src/syntax.sv")
        val found = fixtureLinks(filter(dir), "syntax-error")
        assertEquals(found.toString(), 1, found.size)
        assertEquals(listOf(Link("src/syntax.sv:2", 1, 0, file.toRealPath().toString())), found[0].second)
        assertTrue(found[0].first.startsWith("src/syntax.sv:2: ERROR: syntax error"))
    }

    fun testSyntaxErrorInIncludedFile() {
        val dir = newDir()
        touch(dir, "src/incsyntax.sv")
        val bad = touch(dir, "inc/bad.svh")
        val found = fixtureLinks(filter(dir), "include-syntax-error")
        assertEquals(found.toString(), 1, found.size)
        assertEquals(listOf(Link("inc/bad.svh:1", 0, 0, bad.toRealPath().toString())), found[0].second)
    }

    fun testIncludeNotFoundHasNoLocation() {
        val dir = newDir()
        touch(dir, "src/noinc.sv")
        assertEquals(emptyList<Any>(), fixtureLinks(filter(dir), "include-not-found"))
    }

    fun testImplicitlyDeclaredWarning() {
        val dir = newDir()
        val file = touch(dir, "src/implicit.sv")
        val found = fixtureLinks(filter(dir), "implicit-declared")
        assertEquals(found.toString(), 1, found.size)
        assertEquals(listOf(Link("src/implicit.sv:2", 1, 0, file.toRealPath().toString())), found[0].second)
        assertTrue(found[0].first.contains("Warning: Identifier"))
    }

    fun testLatchLinksNothing() {
        // `ERROR: Latch inferred ...` has no location; the $proc$src/latch.sv:2$1 ids must stay plain.
        val dir = newDir()
        touch(dir, "src/latch.sv")
        assertEquals(emptyList<Any>(), fixtureLinks(filter(dir), "latch"))
    }

    fun testLogicLoopSourceRanges() {
        val dir = newDir()
        val file = touch(dir, "src/loop.sv")
        val found = fixtureLinks(filter(dir), "logic-loop")
        // Only the two `cell ... source:` lines; `$and$src/loop.sv:4$2` in front of them is not linked.
        assertEquals(found.toString(), 2, found.size)
        val byLine = found.associate { it.first.trim() to it.second }
        assertEquals(
            listOf(Link("src/loop.sv:4.14-4.19", 3, 13, file.toRealPath().toString())),
            byLine["cell \$and\$src/loop.sv:4\$2 (\$and) source: src/loop.sv:4.14-4.19"],
        )
        assertEquals(
            listOf(Link("src/loop.sv:3.14-3.19", 2, 13, file.toRealPath().toString())),
            byLine["cell \$or\$src/loop.sv:3\$1 (\$or) source: src/loop.sv:3.14-3.19"],
        )
    }

    fun testInterfacePortWarningAtRangeAndLineStart() {
        val dir = newDir()
        val file = touch(dir, "src/ifc.sv")
        val found = fixtureLinks(filter(dir), "interface-port")
        val asLinks = found.flatMap { it.second }
        assertTrue(found.toString(), asLinks.isNotEmpty())
        assertTrue(
            asLinks.toString(),
            Link("src/ifc.sv:6.15-6.25", 5, 14, file.toRealPath().toString()) in asLinks,
        )
        assertTrue(
            asLinks.toString(),
            Link("src/ifc.sv:6", 5, 0, file.toRealPath().toString()) in asLinks,
        )
        // Nothing but those two shapes is linked: no `$proc$src/ifc.sv:6$2` text is inside a link.
        assertTrue(asLinks.toString(), asLinks.none { '$' in it.text })
    }

    fun testTopNotFoundAndMissingSubmoduleHaveNoLinks() {
        val dir = newDir()
        touch(dir, "src/top.sv")
        touch(dir, "src/missingsub.sv")
        assertEquals(emptyList<Any>(), fixtureLinks(filter(dir), "top-not-found"))
        assertEquals(emptyList<Any>(), fixtureLinks(filter(dir), "missing-submodule"))
    }

    fun testSeveralLocationsOnOneLineAreAllLinked() {
        val dir = newDir()
        val a = touch(dir, "src/a.sv")
        val b = touch(dir, "src/b.sv")
        val got = links(
            filter(dir),
            "src/a.sv:3: Warning: x at src/a.sv:3.5-3.9 and source: src/b.sv:8.2-8.6",
        )
        assertEquals(
            listOf(
                Link("src/a.sv:3", 2, 0, a.toRealPath().toString()),
                Link("src/a.sv:3.5-3.9", 2, 4, a.toRealPath().toString()),
                Link("src/b.sv:8.2-8.6", 7, 1, b.toRealPath().toString()),
            ),
            got,
        )
    }

    fun testInternalIdsAreNotLinked() {
        val dir = newDir()
        touch(dir, "loop.sv")
        // Files that really exist under the internal-id spelling: only the leading `$` rule keeps them unlinked.
        touch(dir, "\$x\$loop.sv")
        touch(dir, "\$proc\$loop.sv")
        val f = filter(dir)
        assertEquals(emptyList<Link>(), links(f, "Creating decoders for process `\\m.\$proc\$loop.sv:7\$3'."))
        assertEquals(emptyList<Link>(), links(f, "  cell \$or\$loop.sv:4\$2 (\$or)"))
        assertEquals(emptyList<Link>(), links(f, "\$proc\$loop.sv:7: ERROR: not a path"))
        assertEquals(emptyList<Link>(), links(f, "Warning: thing at \$x\$loop.sv:7.1-7.5"))
    }

    fun testNonRtlumeExtensionIsNotLinked() {
        val dir = newDir()
        touch(dir, "notes.txt")
        touch(dir, "script.ys")
        val f = filter(dir)
        assertEquals(emptyList<Link>(), links(f, "notes.txt:2: ERROR: syntax error"))
        assertEquals(emptyList<Link>(), links(f, "Warning: something at script.ys:1.1-1.4"))
    }

    fun testMissingFileIsNotLinked() {
        val dir = newDir()
        assertEquals(emptyList<Link>(), links(filter(dir), "src/gone.sv:2: ERROR: syntax error"))
    }

    fun testMissingAbsoluteFileIsNotLinked() {
        val dir = newDir()
        val gone = dir.resolve("gone.sv")
        assertEquals(emptyList<Link>(), links(filter(dir), "$gone:2: ERROR: syntax error"))
    }

    fun testAbsolutePathAndSpaceInPath() {
        val dir = newDir()
        val file = touch(dir, "my proj/a.sv")
        val got = links(RtlumeYosysConsoleFilter(project, "/nonexistent"), "$file:4: ERROR: syntax error")
        assertEquals(listOf(Link("$file:4", 3, 0, file.toRealPath().toString())), got)
        val rel = links(filter(dir), "my proj/a.sv:4: ERROR: syntax error")
        assertEquals(listOf(Link("my proj/a.sv:4", 3, 0, file.toRealPath().toString())), rel)
    }
}
