package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase

class SurferIndexRewriterTest : TestCase() {

    private val html = EmbeddedTestSupport.fixtureIndex()

    fun testAllThreeChangesApplied() {
        val out = SurferIndexRewriter.rewrite(html, "HOOK_HERE();")!!
        assertTrue(out.contains("HOOK_HERE();"))
        assertFalse(out.contains("/*SURFER_SETUP_HOOKS*/"))
        assertFalse(out.contains("goatcounter"))
        assertFalse(out.contains("gc.zgo.at"))
        assertFalse(out.contains("serviceWorker.register"))
    }

    fun testRestOfContentKept() {
        val out = SurferIndexRewriter.rewrite(html, "HOOK_HERE();")!!
        assertTrue(out.contains("import init from './surfer.js';"))
        assertTrue(out.contains("window.on_surfer_error"))
        assertTrue(out.contains("<script src=\"integration.js\"></script>"))
        assertTrue(out.contains("</html>"))
    }

    fun testMissingMarkerFails() {
        assertNull(SurferIndexRewriter.rewrite(html.replace("/*SURFER_SETUP_HOOKS*/", ""), "x"))
    }

    fun testDoubleMarkerFails() {
        assertNull(SurferIndexRewriter.rewrite(html.replace("</body>", "/*SURFER_SETUP_HOOKS*/</body>"), "x"))
    }

    fun testNoGoatcounterFails() {
        val noGc = Regex("<script data-goatcounter.*?</script>", RegexOption.DOT_MATCHES_ALL).replace(html, "")
        assertFalse(noGc.contains("goatcounter"))
        assertNull(SurferIndexRewriter.rewrite(noGc, "x"))
    }

    fun testNoServiceWorkerRegistrationFails() {
        val noSw = html.replace("navigator.serviceWorker.register('sw.js');", "")
        assertFalse(noSw.contains("serviceWorker.register"))
        assertNull(SurferIndexRewriter.rewrite(noSw, "x"))
    }

    fun testFailureReasonIsGiven() {
        val r = SurferIndexRewriter.rewriteChecked(html.replace("/*SURFER_SETUP_HOOKS*/", ""), "x")
        assertTrue(r is SurferIndexRewriter.Result.Failed)
        assertTrue((r as SurferIndexRewriter.Result.Failed).reason.contains("marker"))
    }

    fun testDollarAndBackslashAreLiteral() {
        val hook = "var a = '\$1 \\\\n \\\$0 \$&';"
        val out = SurferIndexRewriter.rewrite(html, hook)!!
        assertTrue(out.contains(hook))
    }

    fun testMarkerInsideStrippedBlockFails() {
        val moved = html.replace("/*SURFER_SETUP_HOOKS*/", "")
            .replace("async src=\"//gc.zgo.at/count.js\"></script>", "async src=\"//gc.zgo.at/count.js\">/*SURFER_SETUP_HOOKS*/</script>")
        assertEquals(1, moved.split("/*SURFER_SETUP_HOOKS*/").size - 1)
        assertNull(SurferIndexRewriter.rewrite(moved, "HOOK();"))
        val r = SurferIndexRewriter.rewriteChecked(moved, "HOOK();")
        assertTrue((r as SurferIndexRewriter.Result.Failed).reason, r.reason.contains("marker"))
    }

    fun testHookContainingScriptEndFails() {
        assertNull(SurferIndexRewriter.rewrite(html, "a</script>b"))
        assertNull(SurferIndexRewriter.rewrite(html, "a</SCRIPT >b"))
        assertNotNull(SurferIndexRewriter.rewrite(html, "a<script>b"))
    }

    fun testHookContainingHtmlCommentOpenFails() {
        val r = SurferIndexRewriter.rewriteChecked(html, "a<!--b")
        assertTrue(r is SurferIndexRewriter.Result.Failed)
        assertTrue((r as SurferIndexRewriter.Result.Failed).reason, r.reason.contains("<!--"))
        assertNotNull(SurferIndexRewriter.rewrite(html, "a<!-b"))
        assertNotNull(SurferIndexRewriter.rewrite(html, "a!--b"))
        assertNotNull(SurferIndexRewriter.rewrite(html, "a--b"))
    }

    fun testHookContainingForbiddenWordFails() {
        assertNull(SurferIndexRewriter.rewrite(html, "var x = 'goatcounter';"))
        assertNull(SurferIndexRewriter.rewrite(html, "var x = 'gc.zgo.at';"))
        assertNull(SurferIndexRewriter.rewrite(html, "navigator.serviceWorker.register('x');"))
    }

    fun testGoatcounterBlockWithOnlyHostIsStripped() {
        val onlyHost = html.replace("data-goatcounter=\"https://example.invalid/count\"", "data-x=\"1\"")
        assertFalse(onlyHost.contains("goatcounter"))
        val out = SurferIndexRewriter.rewrite(onlyHost, "H();")!!
        assertFalse(out.contains("gc.zgo.at"))
    }

    fun testGoatcounterBlockWithOnlyMixedCaseNameIsStripped() {
        val mixed = html.replace("data-goatcounter", "data-GoatCounter").replace("gc.zgo.at", "cdn.example.invalid")
        assertFalse(mixed.contains("gc.zgo.at"))
        val out = SurferIndexRewriter.rewrite(mixed, "H();")!!
        assertFalse(out.contains("goatcounter", ignoreCase = true))
    }

    fun testMixedCaseGoatcounterOutsideScriptFails() {
        val withNoscript = html.replace(
            "<body>",
            "<body><noscript><img src=\"https://x.GoatCounter.com/count\"></noscript>",
        )
        assertTrue(withNoscript.contains("GoatCounter"))
        assertNotNull(SurferIndexRewriter.rewrite(html, "H();"))
        assertNull(SurferIndexRewriter.rewrite(withNoscript, "H();"))
    }

    fun testUpperCaseGcZgoAtOutsideScriptFails() {
        val withNoscript = html.replace(
            "<body>",
            "<body><noscript><img src=\"https://GC.ZGO.AT/count\"></noscript>",
        )
        assertTrue(withNoscript.contains("GC.ZGO.AT"))
        assertNotNull(SurferIndexRewriter.rewrite(html, "H();"))
        assertNull(SurferIndexRewriter.rewrite(withNoscript, "H();"))
    }

    fun testCspConstantExact() {
        assertEquals(
            "default-src 'none'; script-src 'self' 'unsafe-inline' 'wasm-unsafe-eval'; style-src 'self' 'unsafe-inline'; " +
                "img-src 'self' data: blob:; font-src 'self' data:; connect-src 'self'; worker-src 'none'; " +
                "manifest-src 'self'; base-uri 'self'; form-action 'none'; frame-ancestors 'none'",
            SurferIndexRewriter.CSP,
        )
    }
}
