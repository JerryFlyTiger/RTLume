package dev.rtlume.run.waveform

import junit.framework.TestCase

/**
 * PLAN.md §4 M5c spec 1/5: the three-layer `wcpCommand` merge, matching
 * slang-server's own `Config::fromFiles` (`~/Developer/slang-server`
 * `src/Config.cpp:21-90`) - a pure function fed injected file text.
 */
class RtlumeWcpCommandResolverTest : TestCase() {

    /** PLAN.md §4 M10-1h gap: the default command must pass the waveform viewer's own sanity checks. */
    fun testDefaultWcpCommandIsValidForWaveformViewer() {
        assertTrue(RtlumeWaveformViewer.bracesAreConservativelyValid(RtlumeWcpCommandResolver.DEFAULT_WCP_COMMAND))
        assertEquals("surfer", RtlumeWaveformViewer.firstToken(RtlumeWcpCommandResolver.DEFAULT_WCP_COMMAND))
    }

    fun testDefaultsWhenNoLayerSetsIt() {
        val resolution = RtlumeWcpCommandResolver.resolve(null, null, null)
        assertEquals(RtlumeWcpCommandResolver.DEFAULT_WCP_COMMAND, resolution.wcpCommand)
        assertNull(resolution.unreadableConfigFile)
    }

    fun testDefaultsWhenAllFilesMissing() {
        val resolution =
            RtlumeWcpCommandResolver.resolve(workspaceConfText = null, userConfText = null, localConfText = null)
        assertEquals(RtlumeWcpCommandResolver.DEFAULT_WCP_COMMAND, resolution.wcpCommand)
        assertNull(resolution.unreadableConfigFile)
    }

    fun testWorkspaceAlone() {
        val resolution = RtlumeWcpCommandResolver.resolve("""{"wcpCommand": "gtkwave"}""", null, null)
        assertEquals("gtkwave", resolution.wcpCommand)
        assertNull(resolution.unreadableConfigFile)
    }

    fun testUserOverridesWorkspace() {
        val resolution = RtlumeWcpCommandResolver.resolve(
            """{"wcpCommand": "workspace-viewer"}""",
            """{"wcpCommand": "user-viewer"}""",
            null,
        )
        assertEquals("user-viewer", resolution.wcpCommand)
        assertNull(resolution.unreadableConfigFile)
    }

    fun testLocalOverridesUserAndWorkspace() {
        val resolution = RtlumeWcpCommandResolver.resolve(
            """{"wcpCommand": "workspace-viewer"}""",
            """{"wcpCommand": "user-viewer"}""",
            """{"wcpCommand": "local-viewer"}""",
        )
        assertEquals("local-viewer", resolution.wcpCommand)
        assertNull(resolution.unreadableConfigFile)
    }

    fun testLaterLayerWithoutWcpCommandDoesNotClearEarlierLayer() {
        val resolution = RtlumeWcpCommandResolver.resolve(
            """{"wcpCommand": "workspace-viewer"}""",
            """{"otherKey": 1}""",
            """{}""",
        )
        assertEquals("workspace-viewer", resolution.wcpCommand)
        assertNull(resolution.unreadableConfigFile)
    }

    fun testNonStringWcpCommandIsSkipped() {
        val resolution = RtlumeWcpCommandResolver.resolve("""{"wcpCommand": 42}""", null, null)
        assertEquals(RtlumeWcpCommandResolver.DEFAULT_WCP_COMMAND, resolution.wcpCommand)
        assertNull(resolution.unreadableConfigFile)
    }

    fun testBlankTextIsSkipped() {
        val resolution = RtlumeWcpCommandResolver.resolve("""{"wcpCommand": "workspace-viewer"}""", "", "   ")
        assertEquals("workspace-viewer", resolution.wcpCommand)
        assertNull(resolution.unreadableConfigFile)
    }

    /**
     * PLAN.md §4 M5c 第 1 輪冷讀 item 2: JSON that fails to *parse* (as opposed
     * to a missing key or a valid-JSON-but-wrong-typed value) must mark the
     * whole result unreadable, not silently fall back to an earlier layer -
     * Gson throws on "not json at all" the same way it throws on a trailing
     * comma (tested separately below), and both are cases where we can't
     * tell what slang-server's more lenient yyjson parser actually read.
     */
    fun testUnparseableJsonMarksResultUnreadable() {
        val resolution =
            RtlumeWcpCommandResolver.resolve("""{"wcpCommand": "workspace-viewer"}""", "not json at all", null)
        assertEquals("~/.slang/server.json", resolution.unreadableConfigFile)
    }

    /**
     * PLAN.md §4 M5c 第 1 輪冷讀 item 2's motivating case: slang-server's yyjson
     * is built with `ALLOW_TRAILING_COMMAS` (`~/Developer/slang-server`
     * `src/Config.cpp:16`) and would parse this fine, but Gson rejects the
     * trailing comma - the fail-safe must not claim the merge succeeded with
     * whatever the previous layer set.
     */
    fun testTrailingCommaMarksResultUnreadable() {
        val resolution = RtlumeWcpCommandResolver.resolve(
            """{"wcpCommand": "workspace-viewer"}""",
            null,
            """{"wcpCommand": "local-viewer",}""",
        )
        assertEquals(".slang/local/server.json", resolution.unreadableConfigFile)
    }

    fun testFirstUnreadableLayerStopsTheMergeEvenIfALaterLayerWouldParse() {
        val resolution = RtlumeWcpCommandResolver.resolve(
            """{"wcpCommand": "workspace-viewer"}""",
            "not json at all",
            """{"wcpCommand": "local-viewer"}""",
        )
        assertEquals("~/.slang/server.json", resolution.unreadableConfigFile)
    }
}
