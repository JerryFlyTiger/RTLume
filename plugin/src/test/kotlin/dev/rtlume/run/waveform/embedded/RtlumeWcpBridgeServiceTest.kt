package dev.rtlume.run.waveform.embedded

import dev.rtlume.RtlumePlatformTestCase

/**
 * Deliberately never calls `prepareLaunch()` or `openViewer()` on a live bridge: that would start the app-level
 * HTTP server inside the test JVM, and the platform's thread-leak check would report its threads.
 * The one exception is `testDisposeDisposesBridge`, which calls `prepareLaunch()` on a disposed bridge; that
 * returns null before the HTTP server is touched.
 */
class RtlumeWcpBridgeServiceTest : RtlumePlatformTestCase() {

    fun testServiceIsPerProjectSingletonWithFreshBridge() {
        val first = RtlumeWcpBridgeService.getInstance(project)
        val second = RtlumeWcpBridgeService.getInstance(project)
        assertSame(first, second)
        // The Opener reads the bridge state this way (a light service must be visible to getServiceIfCreated).
        assertSame(first, project.getServiceIfCreated(RtlumeWcpBridgeService::class.java))
        assertEquals(BridgeState.NONE, first.bridge.state)
    }

    fun testDisposeDisposesBridge() {
        val svc = RtlumeWcpBridgeService() // constructed directly: the project's own singleton is left alone
        svc.dispose()
        // prepareLaunch checks `disposed` before touching the HTTP server; a no-op dispose would start it and fail here.
        assertNull(svc.bridge.prepareLaunch())
    }
}
