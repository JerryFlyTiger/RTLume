package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Every other embedded test uses fixtures. This one feeds the real vendored `third_party/surfer-web/` to the real
 * validation path, so a Surfer upgrade or a rewriter change that would silently disable the embedded viewer
 * (NO_DIST) turns the build red instead.
 */
class SurferVendoredDistTest : TestCase() {

    private fun vendoredDir(): Path {
        val prop = System.getProperty("rtlume.test.vendoredSurferDir")
        assertFalse("system property rtlume.test.vendoredSurferDir is not set (see plugin/build.gradle.kts)", prop.isNullOrBlank())
        val dir = Paths.get(prop!!)
        assertTrue("vendored Surfer dir is not a directory: $dir", Files.isDirectory(dir))
        return dir
    }

    fun testLocatorAcceptsVendoredDist() {
        val dir = vendoredDir()
        assertEquals(dir.toRealPath(), SurferDistLocator.locate(dir, null, null))
    }

    /** Walks the production layer 3: `<plugin>/lib/x.jar` -> `<plugin>/surfer` holding the real vendored dist. */
    fun testPluginLayoutFindsVendoredDist() {
        val src = vendoredDir()
        val tmp = Files.createTempDirectory("rtlume-surfer-layout")
        try {
            val surfer = Files.createDirectories(tmp.resolve("RTLume").resolve("surfer"))
            Files.newDirectoryStream(src).use { stream ->
                for (f in stream) {
                    if (Files.isRegularFile(f)) Files.copy(f, surfer.resolve(f.fileName.toString()))
                }
            }
            val jar = tmp.resolve("RTLume").resolve("lib").resolve("x.jar").toString()
            assertEquals(surfer.toRealPath(), SurferDistLocator.locate(null, null, SurferDistLocator.pluginPathOf(jar)))
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    fun testRewriterAcceptsVendoredIndexHtml() {
        val html = String(Files.readAllBytes(vendoredDir().resolve("index.html")), Charsets.UTF_8)
        val result = SurferIndexRewriter.rewriteChecked(html, "/*hook*/")
        assertFalse("rewriteChecked failed on the vendored index.html: $result", result is SurferIndexRewriter.Result.Failed)
    }
}
