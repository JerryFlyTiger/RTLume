package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

class SurferDistLocatorTest : TestCase() {

    private lateinit var tmp: Path

    override fun setUp() {
        super.setUp()
        tmp = Files.createTempDirectory("rtlume-locator")
    }

    override fun tearDown() {
        try {
            EmbeddedTestSupport.deleteAndAssertGone(tmp)
        } finally {
            super.tearDown()
        }
    }

    private fun dist(name: String): Path = tmp.resolve(name).also { EmbeddedTestSupport.writeDist(it) }

    fun testOverrideWinsOverOthers() {
        val a = dist("a")
        val b = dist("b")
        val pluginDir = tmp.resolve("plug")
        EmbeddedTestSupport.writeDist(pluginDir.resolve("surfer"))
        assertEquals(a.toRealPath(), SurferDistLocator.locate(a, b.toString(), pluginDir))
    }

    fun testSystemPropertyBeatsPluginDir() {
        val b = dist("b")
        val pluginDir = tmp.resolve("plug")
        EmbeddedTestSupport.writeDist(pluginDir.resolve("surfer"))
        assertEquals(b.toRealPath(), SurferDistLocator.locate(null, b.toString(), pluginDir))
    }

    fun testPluginDirUsedLast() {
        val pluginDir = tmp.resolve("plug")
        EmbeddedTestSupport.writeDist(pluginDir.resolve("surfer"))
        assertEquals(pluginDir.resolve("surfer").toRealPath(), SurferDistLocator.locate(null, null, pluginDir))
    }

    fun testInvalidFirstLayerFallsThrough() {
        val bad = tmp.resolve("bad")
        Files.createDirectories(bad)
        val b = dist("b")
        assertEquals(b.toRealPath(), SurferDistLocator.locate(bad, b.toString(), null))
    }

    fun testAllInvalidOrAbsentIsNull() {
        val bad = tmp.resolve("bad")
        Files.createDirectories(bad)
        assertNull(SurferDistLocator.locate(bad, tmp.resolve("missing").toString(), tmp.resolve("noplug")))
        assertNull(SurferDistLocator.locate(null, null, null))
        assertNull(SurferDistLocator.locate(null, "", null))
    }

    fun testEachValidationConditionMissingOnce() {
        val fallback = dist("fallback")
        // not a directory
        val aFile = tmp.resolve("afile")
        Files.writeString(aFile, "x")
        assertEquals(fallback.toRealPath(), SurferDistLocator.locate(aFile, fallback.toString(), null))
        // each missing file
        for (missing in listOf("index.html", "surfer.js", "surfer_bg.wasm")) {
            val d = dist("no-$missing")
            Files.delete(d.resolve(missing))
            assertEquals("missing $missing", fallback.toRealPath(), SurferDistLocator.locate(d, fallback.toString(), null))
        }
        // index.html is a directory, not a regular file
        val dirIndex = dist("dirindex")
        Files.delete(dirIndex.resolve("index.html"))
        Files.createDirectory(dirIndex.resolve("index.html"))
        assertEquals(fallback.toRealPath(), SurferDistLocator.locate(dirIndex, fallback.toString(), null))
        // index.html without the marker
        val noMarker = tmp.resolve("nomarker")
        EmbeddedTestSupport.writeDist(noMarker, "<html></html>")
        assertEquals(fallback.toRealPath(), SurferDistLocator.locate(noMarker, fallback.toString(), null))
    }

    fun testBlankSystemPropertyIsNoCandidate() {
        // "" would turn into Paths.get("") = the current working directory; it must not be a candidate.
        for (blank in listOf("", " ", "   ", "\t")) {
            assertEquals(blank, emptyList<Path>(), SurferDistLocator.candidates(null, blank, null))
            assertNull(blank, SurferDistLocator.locate(null, blank, null))
        }
        val a = dist("a")
        assertEquals(listOf(a), SurferDistLocator.candidates(null, a.toString(), null))
    }

    fun testIndexThatCannotBeRewrittenIsInvalid() {
        val fallback = dist("fallback")
        // has the marker but no goatcounter block: the rewriter refuses it, so the dist is unusable.
        val unrewritable = tmp.resolve("unrewritable")
        EmbeddedTestSupport.writeDist(unrewritable, "<html><script>/*SURFER_SETUP_HOOKS*/</script></html>")
        assertEquals(fallback.toRealPath(), SurferDistLocator.locate(unrewritable, fallback.toString(), null))
        assertNull(SurferDistLocator.locate(unrewritable, null, null))
    }

    fun testPluginPathOf() {
        assertEquals(Paths.get("/x/plugins/RTLume"), SurferDistLocator.pluginPathOf("/x/plugins/RTLume/lib/a.jar"))
        assertNull(SurferDistLocator.pluginPathOf("/a.jar"))
        assertNull(SurferDistLocator.pluginPathOf(null))
    }

    fun testResultIsRealPath() {
        val real = dist("real")
        val link = tmp.resolve("link")
        Files.createSymbolicLink(link, real)
        assertEquals(real.toRealPath(), SurferDistLocator.locate(link, null, null))
    }
}
