package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase

/** Static checks of the page-side hook. Behaviour is covered by SurferHookJsBehaviorTest. */
class SurferHookJsTest : TestCase() {

    private val hook = RtlumeSurferHttpServer.HOOK_JS
    private val bootMarker = "/*RTLUME_BOOT*/"

    fun testHookIsLoadedAndNotEmpty() {
        assertTrue(hook.isNotBlank())
    }

    fun testRewriterAcceptsHookAndKeepsItWhole() {
        val r = SurferIndexRewriter.rewriteChecked(EmbeddedTestSupport.fixtureIndex(), hook)
        assertTrue(r.toString().take(300), r is SurferIndexRewriter.Result.Ok)
        assertTrue((r as SurferIndexRewriter.Result.Ok).html.contains(hook))
    }

    fun testOnlyPlainAsciiAndNewlines() {
        for ((i, c) in hook.withIndex()) {
            assertTrue("char code ${c.code} at $i", c.code <= 0x7E)
            assertFalse("control char ${c.code} at $i", c.code < 0x20 && c != '\n')
        }
    }

    fun testBootMarkerAppearsExactlyOnce() {
        assertEquals(1, hook.split(bootMarker).size - 1)
    }

    fun testFrontPartTouchesNoBrowserGlobal() {
        val front = hook.substringBefore(bootMarker)
        for (word in listOf(
            "window", "location", "setTimeout", "import", "document", "globalThis", "self", "navigator", "XMLHttpRequest",
        )) {
            assertFalse("front part contains '$word'", front.contains(word))
        }
        val bareFetch = Regex("(?<![.\\w])fetch\\(")
        assertFalse("front part calls a global fetch(", bareFetch.containsMatchIn(front))
        assertTrue(front.contains("env.fetch("))
    }

    fun testBootPart() {
        val boot = hook.substringAfter(bootMarker)
        assertTrue(boot.contains("rtlumeVtFromHash(location.hash)"))
        assertTrue(boot.contains("import('./surfer.js')"))
        assertFalse(boot.contains("await rtlumeBridge"))
    }

    fun testForbiddenStringsAbsent() {
        val forbidden = listOf(
            "<!--", "</script", "goatcounter", "gc.zgo.at", "serviceWorker.register", "/*SURFER_SETUP_HOOKS*/",
        )
        for (s in forbidden) {
            assertFalse("hook contains '$s'", hook.contains(s, ignoreCase = true))
        }
    }

    fun testRequestPathsAreAbsoluteVtPaths() {
        assertFalse(hook.contains("Promise.all"))
        assertTrue(hook.contains("'/v/'"))
        assertFalse(hook.contains("'v/"))
        assertFalse(hook.contains("\"./v/"))
    }
}
