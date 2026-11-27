package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase

private typealias Nav = SurferRequestPolicy.Navigation

class SurferRequestPolicyTest : TestCase() {
    private val origin = "http://127.0.0.1:1234"

    fun testSameOrigin() {
        for (u in listOf(origin, "$origin/", "$origin/surfer/index.html", "$origin?x", "$origin#y")) {
            assertTrue(u, SurferRequestPolicy.isSameOrigin(u, origin))
            assertTrue(u, SurferRequestPolicy.isResourceAllowed(u, origin))
        }
    }

    fun testForeignUrlsBlocked() {
        val urls = listOf(
            "http://127.0.0.1:12345/",
            "http://127.0.0.1:1234@evil.test/",
            "http://127.0.0.1:1234.evil.test/",
            "http://localhost:1234/",
            "https://127.0.0.1:1234/",
            "http://gc.zgo.at/count.js",
            "https://gitlab.com/surfer-project/surfer/issues/new",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "devtools://devtools/",
            "chrome-error://chromewebdata/",
            "ws://127.0.0.1:1234/",
        )
        for (u in urls) {
            assertFalse(u, SurferRequestPolicy.isSameOrigin(u, origin))
            assertFalse(u, SurferRequestPolicy.isResourceAllowed(u, origin))
        }
    }

    fun testDataBlobAboutBlank() {
        for (u in listOf("data:application/wasm;base64,AA==", "about:blank", "blob:$origin/uuid")) {
            assertTrue(u, SurferRequestPolicy.isResourceAllowed(u, origin))
        }
        for (u in listOf("blob:http://evil.test/uuid", "blob:null/uuid")) {
            assertFalse(u, SurferRequestPolicy.isResourceAllowed(u, origin))
        }
    }

    fun testEmptyOriginAllowsOnlyDataAndAboutBlank() {
        assertFalse(SurferRequestPolicy.isSameOrigin("http://127.0.0.1:1234/", ""))
        assertFalse(SurferRequestPolicy.isSameOrigin("", ""))
        assertFalse(SurferRequestPolicy.isResourceAllowed("http://127.0.0.1:1234/", ""))
        assertFalse(SurferRequestPolicy.isResourceAllowed("blob:/x", ""))
        assertTrue(SurferRequestPolicy.isResourceAllowed("data:,x", ""))
        assertTrue(SurferRequestPolicy.isResourceAllowed("about:blank", ""))
    }

    fun testNavigation() {
        val ext = "https://gitlab.com/surfer-project/surfer"
        data class C(val url: String, val gesture: Boolean, val redirect: Boolean, val want: Nav)
        val cases = listOf(
            C("$origin/surfer/index.html", false, false, Nav.ALLOW),
            C("about:blank", false, false, Nav.ALLOW),
            C(ext, true, false, Nav.OPEN_EXTERNALLY),
            C(ext, false, false, Nav.CANCEL),
            C(ext, true, true, Nav.CANCEL),
            C("http://example.test/", true, false, Nav.CANCEL),
            C("javascript:alert(1)", true, false, Nav.CANCEL),
            C("data:text/html,x", true, false, Nav.CANCEL),
            C("blob:$origin/uuid", true, false, Nav.CANCEL),
        )
        for (c in cases) {
            assertEquals(c.url + " gesture=" + c.gesture + " redirect=" + c.redirect, c.want,
                SurferRequestPolicy.navigation(c.url, origin, c.gesture, c.redirect))
        }
    }

    fun testCancelsNavigation() {
        assertFalse(SurferRequestPolicy.cancelsNavigation(Nav.ALLOW))
        assertTrue(SurferRequestPolicy.cancelsNavigation(Nav.CANCEL))
        assertTrue(SurferRequestPolicy.cancelsNavigation(Nav.OPEN_EXTERNALLY))
    }

    fun testCancelsResource() {
        assertFalse(SurferRequestPolicy.cancelsResource("$origin/surfer/surfer.js", origin))
        assertTrue(SurferRequestPolicy.cancelsResource("http://gc.zgo.at/count.js", origin))
    }

    fun testOriginOf() {
        assertEquals(origin, SurferRequestPolicy.originOf("$origin/surfer/index.html#vt=abc"))
        assertEquals(origin, SurferRequestPolicy.originOf(origin))
        assertNull(SurferRequestPolicy.originOf("https://127.0.0.1:1234/x"))
        assertNull(SurferRequestPolicy.originOf("about:blank"))
        assertNull(SurferRequestPolicy.originOf(""))
        assertNull(SurferRequestPolicy.originOf("http://127.0.0.1/"))
        assertNull(SurferRequestPolicy.originOf("http://u:p@127.0.0.1:1234/"))
    }

    fun testRedactPageText() {
        val wave = "0123456789abcdef"
        val vt = "0123456789abcdef0123456789abcdef"
        val out = redactPageText("GET /w/$wave/a.vcd page#vt=$vt end")
        assertFalse(out, out.contains(wave))
        assertFalse(out, out.contains(vt))
        assertTrue(out, out.contains("/w/<redacted>"))
        assertTrue(out, out.contains("vt=<redacted>"))
        val short = "x#vt=" + vt.dropLast(1)
        assertEquals(short, redactPageText(short))
        assertEquals("nothing here", redactPageText("nothing here"))
        val path = redactPageText("http://127.0.0.1:1234/v/$vt/poll?after=3")
        assertEquals("http://127.0.0.1:1234/v/<redacted>/poll?after=3", path)
        val shortPath = "http://127.0.0.1:1234/v/" + vt.dropLast(1) + "/poll"
        assertEquals(shortPath, redactPageText(shortPath))
        assertEquals("x#vt=<redacted>", redactPageText("x#vt=${vt}0"))
        assertEquals("/v/<redacted>/poll", redactPageText("/v/${vt}abc/poll"))
    }

    fun testOneLineForLogRedactsBeforeCutting() {
        val vt = "0123456789abcdef".repeat(2)
        val out = oneLineForLog("x".repeat(470) + "#vt=" + vt)
        assertFalse(out, Regex("vt=[0-9a-f]").containsMatchIn(out))
        assertTrue(out, out.endsWith("vt=<redacted>"))
    }

    fun testOneLineForLogHasNoLineBreaks() {
        val out = oneLineForLog("a\r\nb\nc\rd")
        assertFalse(out, out.contains('\r') || out.contains('\n'))
        assertEquals("a  b c d", out)
    }

    fun testOneLineForLogNullIsEmpty() {
        assertEquals("", oneLineForLog(null))
    }

    fun testOneLineForLogCapsLength() {
        assertEquals(500, oneLineForLog("y".repeat(900)).length)
    }
}
