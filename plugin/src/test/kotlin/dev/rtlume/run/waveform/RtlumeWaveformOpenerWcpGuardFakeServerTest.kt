package dev.rtlume.run.waveform

import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.RtlumeFakeServerLspTestCase
import dev.rtlume.lsp.SlangWcpSentinel
import dev.rtlume.project.RtlumeProjectPaths
import dev.rtlume.run.waveform.embedded.BridgeState
import dev.rtlume.run.waveform.embedded.EmbeddedTestSupport
import dev.rtlume.run.waveform.embedded.EmbeddedWaveformHost
import dev.rtlume.run.waveform.embedded.SurferDistLocator
import dev.rtlume.settings.RtlumeSettings
import dev.rtlume.settings.RtlumeWaveformViewerMode
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/**
 * M33 S2a: the sentinel gate in [RtlumeWaveformOpener], on both paths. The sentinel is injected through
 * `testWcpSentinelSource` (the fake server is a Socket channel and has none). Legacy-path tests that send use a
 * fake viewer script by absolute path, so they never depend on this machine's PATH; G10 points at a missing path,
 * and embedded tests keep the default viewer command (a fake wcpCommand would make the verdict not ELIGIBLE).
 */
class RtlumeWaveformOpenerWcpGuardFakeServerTest : RtlumeFakeServerLspTestCase() {

    private class RecordingFallback : RtlumeWaveformOpener.Fallback {
        val externalViewerCalls = CopyOnWriteArrayList<Pair<String, String>>()
        val systemDefaultCalls = CopyOnWriteArrayList<String>()
        val surferCalls = CopyOnWriteArrayList<Pair<String, String>>()
        val total: Int get() = externalViewerCalls.size + systemDefaultCalls.size + surferCalls.size

        /** When set, openWithSurfer records the call and then throws it. */
        @Volatile
        var surferFailure: Exception? = null

        /** When set, openWithExternalViewer records the call and then throws it. */
        @Volatile
        var externalFailure: Exception? = null

        /** When set, openWithSystemDefault records the call and then throws it. */
        @Volatile
        var systemDefaultFailure: Exception? = null

        override fun openWithExternalViewer(path: String, viewerPath: String) {
            externalViewerCalls.add(path to viewerPath)
            externalFailure?.let { throw it }
        }

        override fun openWithSystemDefault(path: String) {
            systemDefaultCalls.add(path)
            systemDefaultFailure?.let { throw it }
        }

        override fun openWithSurfer(path: String, surferPath: String) {
            surferCalls.add(path to surferPath)
            surferFailure?.let { throw it }
        }
    }

    private object QuietHost : EmbeddedWaveformHost {
        override fun isSupported(): Boolean = true
        override fun show(project: com.intellij.openapi.project.Project) {}
    }

    private object UnsupportedHost : EmbeddedWaveformHost {
        override fun isSupported(): Boolean = false
        override fun show(project: com.intellij.openapi.project.Project) {}
    }

    private val recordingFallback = RecordingFallback()
    private val notifications = CopyOnWriteArrayList<Notification>()
    private var notificationDisposable: com.intellij.openapi.Disposable? = null
    private var distDir: Path? = null
    private var savedMode: RtlumeWaveformViewerMode? = null
    private var savedExternalPath: String? = null
    private val fakeViewerDirs = mutableListOf<File>()
    private var savedOverride: Path? = null
    private var savedFallback: RtlumeWaveformOpener.Fallback? = null
    private val fakeViewers = mutableListOf<File>()

    override fun setUp() {
        super.setUp()
        val settings = RtlumeSettings.getInstance()
        savedMode = settings.waveformViewerMode
        savedExternalPath = settings.externalWaveformViewerPath
        savedOverride = SurferDistLocator.testOverride
        savedFallback = RtlumeWaveformOpener.fallback
        RtlumeWaveformOpener.fallback = recordingFallback
        RtlumeWaveformOpener.testSurferResolver = { _, _ -> null }
        RtlumeWaveformOpener.homeDir = null
        val disposable = Disposer.newDisposable()
        notificationDisposable = disposable
        project.messageBus.connect(disposable).subscribe(
            Notifications.TOPIC,
            object : Notifications {
                override fun notify(notification: Notification) {
                    notifications.add(notification)
                }
            },
        )
    }

    override fun tearDown() {
        val dist = distDir
        val viewers = fakeViewers.toList()
        val viewerDirs = fakeViewerDirs.toList()
        val disposable = notificationDisposable
        val mode = savedMode
        val external = savedExternalPath
        val override = savedOverride
        val originalFallback = savedFallback
        var firstFailure: Throwable? = null
        try {
            // Each restore is independent: one failing must not skip the others.
            val restores = listOf<() -> Unit>(
                { if (originalFallback != null) RtlumeWaveformOpener.fallback = originalFallback },
                { RtlumeWaveformOpener.testSurferResolver = null },
                { RtlumeWaveformOpener.homeDir = System.getProperty("user.home") },
                { RtlumeWaveformOpener.testBridgeStateSource = null },
                { RtlumeWaveformOpener.testWcpSentinelSource = null },
                { SurferDistLocator.testOverride = override },
                { if (mode != null) RtlumeSettings.getInstance().waveformViewerMode = mode },
                { if (external != null) RtlumeSettings.getInstance().externalWaveformViewerPath = external },
                { RtlumeSettings.getInstance().slangServerPath = "" },
            )
            for (restore in restores) {
                try {
                    restore()
                } catch (t: Throwable) {
                    if (firstFailure == null) firstFailure = t else firstFailure.addSuppressed(t)
                }
            }
            if (firstFailure != null) throw firstFailure
        } finally {
            try {
                if (disposable != null) Disposer.dispose(disposable)
                viewers.forEach { it.delete() }
                viewerDirs.forEach { it.delete() }
            } finally {
                try {
                    if (dist != null) EmbeddedTestSupport.deleteAndAssertGone(dist)
                } finally {
                    try {
                        super.tearDown()
                    } catch (t: Throwable) {
                        val first = firstFailure
                        if (first == null) throw t
                        first.addSuppressed(t)
                    }
                }
            }
        }
    }

    // ---- helpers ----

    private fun createFakeViewerScript(): File {
        val script = File.createTempFile("rtlume-fake-viewer", ".sh")
        script.writeText("#!/bin/sh\nexit 0\n")
        script.setExecutable(true)
        script.deleteOnExit()
        fakeViewers.add(script)
        return script
    }

    /** A script called `surfer` in its own temp dir, so the surfer fallback layer applies (legacy path, absolute path). */
    private fun createFakeSurferScript(): File {
        val dir = Files.createTempDirectory("rtlume-fake-surfer").toFile()
        dir.deleteOnExit()
        fakeViewerDirs.add(dir)
        val script = File(dir, "surfer")
        script.writeText("#!/bin/sh\nexit 0\n")
        script.setExecutable(true)
        script.deleteOnExit()
        fakeViewers.add(script)
        return script
    }

    /** [withFakeViewer]: the local layer names a fake script (legacy path); the embedded verdict needs the default command. */
    private fun startClient(withFakeViewer: Boolean = false, missingViewer: Boolean = false, viewerNamedSurfer: Boolean = false): VirtualFile {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val root = psiFile.virtualFile.parent
        if (withFakeViewer || missingViewer || viewerNamedSurfer) {
            val viewer = when {
                missingViewer -> File.createTempFile("rtlume-missing-viewer", "").also { it.delete() }
                viewerNamedSurfer -> createFakeSurferScript()
                else -> createFakeViewerScript()
            }
            WriteAction.runAndWait<RuntimeException> {
                val dir = VfsUtil.createDirectoryIfMissing(root, ".slang/local")
                val file = dir.findChild("server.json") ?: dir.createChildData(this, "server.json")
                file.setBinaryContent("{\n  \"wcpCommand\": \"${viewer.absolutePath} {}\"\n}\n".toByteArray())
            }
        }
        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)
        return root
    }

    /** Embedded conditions, set only after the client runs (see RtlumeWaveformOpenerEmbeddedFakeServerTest). */
    private fun enableEmbedded(host: EmbeddedWaveformHost = QuietHost) {
        RtlumeSettings.getInstance().waveformViewerMode = RtlumeWaveformViewerMode.EMBEDDED_WHEN_AVAILABLE
        val dist = Files.createTempDirectory("rtlume-s2a-dist")
        distDir = dist
        EmbeddedTestSupport.writeDist(dist)
        SurferDistLocator.testOverride = dist
        ExtensionTestUtil.maskExtensions(EmbeddedWaveformHost.EP_NAME, listOf(host), testRootDisposable)
    }

    private fun fresh() = SlangWcpSentinel()
    private fun awaiting() = SlangWcpSentinel().apply { markSent() }
    private fun linked() = awaiting().apply { feed("WCP connection established\n") }
    private fun dead() = linked().apply { feed("WCP server disconnected\n") }

    private fun inject(sentinel: SlangWcpSentinel?) {
        RtlumeWaveformOpener.testWcpSentinelSource = { sentinel }
    }

    private fun vcdPathIn(root: VirtualFile): String = File(root.path, "wave.vcd").absolutePath

    private fun sentOpenWaveform() = fakeServer.executeCommandRequests.filter { it.command == "slang.openWaveform" }

    private fun contents(): List<String> = notifications.map { it.content }

    private fun settle() {
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        Thread.sleep(500)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    private fun assertSends(path: String, expectedTotalSent: Int) {
        RtlumeWaveformOpener.openWaveform(project, path)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected ${expectedTotalSent} sends; sent=${sentOpenWaveform().size}, fallback=${recordingFallback.total}" },
            { sentOpenWaveform().size >= expectedTotalSent || recordingFallback.total > 0 },
            15,
        )
        settle()
        assertEquals("fallback=${recordingFallback.systemDefaultCalls}, notifications=${contents()}", expectedTotalSent, sentOpenWaveform().size)
        assertEquals(0, recordingFallback.total)
        assertTrue("no notification expected: ${contents()}", notifications.isEmpty())
    }

    /** Blocked open: no send (counted on the fake server), one fallback, one notification that has [expected] and a restart action. */
    private fun assertBlocked(path: String, expected: String, alreadySent: Int = 0) {
        RtlumeWaveformOpener.openWaveform(project, path)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected fallback and '$expected'; fallback=${recordingFallback.total}, notifications=${contents()}" },
            { recordingFallback.total > 0 && contents().any { it.contains(expected) } },
            15,
        )
        settle()
        assertEquals("slang.openWaveform must not be sent again", alreadySent, sentOpenWaveform().size)
        assertEquals(listOf(path), recordingFallback.systemDefaultCalls)
        assertTrue(recordingFallback.surferCalls.isEmpty())
        assertTrue(recordingFallback.externalViewerCalls.isEmpty())
        val matching = notifications.filter { it.content.contains(expected) }
        assertEquals("notifications=${contents()}", 1, matching.size)
        assertTrue(matching.single().actions.any { it.templateText == "Restart slang-server" })
        assertEquals("notifications=${contents()}", 1, notifications.size)
    }

    // ---- legacy path ----

    fun testG1LegacyFreshSends() {
        val root = startClient(withFakeViewer = true)
        val s = fresh()
        inject(s)
        assertSends(vcdPathIn(root), 1)
        assertEquals(SlangWcpSentinel.State.AWAITING, s.state)
    }

    fun testG2LegacyLinkedSends() {
        val root = startClient(withFakeViewer = true)
        inject(linked())
        assertSends(vcdPathIn(root), 1)
    }

    fun testG3LegacyDeadFallsBackWithLinkLost() {
        val root = startClient(withFakeViewer = true)
        inject(dead())
        assertBlocked(vcdPathIn(root), "lost its WCP connection")
    }

    fun testG4LegacyAwaitingFallsBackWithNotConnected() {
        val root = startClient(withFakeViewer = true)
        inject(awaiting())
        assertBlocked(vcdPathIn(root), "hasn't connected")
    }

    fun testG5LegacyNullSentinelSendsTwice() {
        val root = startClient(withFakeViewer = true)
        inject(null)
        val path = vcdPathIn(root)
        assertSends(path, 1)
        assertSends(path, 2)
    }

    // ---- surfer fallback layer (S2b2) ----

    /** Blocked open (G6 setup) with the surfer resolver returning a fake path; waits for the fallback and the link-lost notification. */
    private fun openBlockedG6(): String {
        val root = startClient()
        enableEmbedded()
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.ELIGIBLE }
        inject(dead())
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected fallback and notification; fallback=${recordingFallback.total}, notifications=${contents()}" },
            { recordingFallback.systemDefaultCalls.size + recordingFallback.surferCalls.size + recordingFallback.externalViewerCalls.size > 0 && contents().any { it.contains("lost its connection") } },
            15,
        )
        settle()
        return path
    }

    /** S1 goes through the embedded `WcpGuard.LINK_LOST` branch. */
    fun testS1BlockedOpenGoesToSurferWhenResolverFindsIt() {
        val resolverCalls = CopyOnWriteArrayList<Pair<String, Path?>>()
        RtlumeWaveformOpener.testSurferResolver = { cmd, root ->
            resolverCalls.add(cmd to root)
            "/fake/surfer"
        }
        val path = openBlockedG6()
        assertEquals(listOf(path to "/fake/surfer"), recordingFallback.surferCalls)
        // Same derivation as RtlumeWaveformOpener.projectRootPath; non-null guards against a vacuous comparison.
        val expectedRoot = RtlumeProjectPaths.projectRoot(project)?.toNioPath()
        assertNotNull(expectedRoot)
        assertEquals(listOf(expectedRoot), resolverCalls.map { it.second })
        assertTrue(recordingFallback.systemDefaultCalls.isEmpty())
        assertTrue(recordingFallback.externalViewerCalls.isEmpty())
        assertEquals("notifications=${contents()}", 1, notifications.filter { it.content.contains("lost its connection") }.size)
    }

    fun testS2SurferFailureFallsBackToSystemDefaultAndStillNotifies() {
        RtlumeWaveformOpener.testSurferResolver = { _, _ -> "/fake/surfer" }
        recordingFallback.surferFailure = com.intellij.execution.ExecutionException("surfer failed to start (test)")
        val path = openBlockedG6()
        assertEquals(listOf(path to "/fake/surfer"), recordingFallback.surferCalls)
        assertEquals(listOf(path), recordingFallback.systemDefaultCalls)
        assertEquals("notifications=${contents()}", 1, notifications.filter { it.content.contains("lost its connection") }.size)
    }

    fun testS3ExternalViewerBeatsSurfer() {
        RtlumeWaveformOpener.testSurferResolver = { _, _ -> "/fake/surfer" }
        RtlumeSettings.getInstance().externalWaveformViewerPath = "/opt/some-viewer"
        val path = openBlockedG6()
        assertEquals(listOf(path to "/opt/some-viewer"), recordingFallback.externalViewerCalls)
        assertTrue(recordingFallback.surferCalls.isEmpty())
        assertTrue(recordingFallback.systemDefaultCalls.isEmpty())
    }

    /** S7: the legacy path (`decideLegacy`) with a viewer that starts but a dead link; the surfer layer applies there too. */
    fun testS7LegacyBlockedOpenGoesToSurfer() {
        RtlumeWaveformOpener.testSurferResolver = { _, _ -> "/fake/surfer" }
        val root = startClient(viewerNamedSurfer = true)
        inject(dead())
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected surfer fallback and link-lost notification; fallback=${recordingFallback.total}, notifications=${contents()}" },
            { recordingFallback.surferCalls.isNotEmpty() && contents().any { it.contains("lost its WCP connection") } },
            15,
        )
        settle()
        assertEquals(listOf(path to "/fake/surfer"), recordingFallback.surferCalls)
        assertTrue(recordingFallback.systemDefaultCalls.isEmpty())
        assertTrue(sentOpenWaveform().isEmpty())
    }

    /** S8 (embedded `WcpGuard.NOT_CONNECTED`): the G7 setup. */
    fun testS8EmbeddedNotConnectedGoesToSurfer() {
        RtlumeWaveformOpener.testSurferResolver = { _, _ -> "/fake/surfer" }
        val root = startClient()
        enableEmbedded()
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.ELIGIBLE }
        inject(awaiting())
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected surfer fallback and not-connected notification; fallback=${recordingFallback.total}, notifications=${contents()}" },
            { recordingFallback.surferCalls.isNotEmpty() && contents().any { it.contains("hasn't connected") } },
            15,
        )
        settle()
        assertEquals(listOf(path to "/fake/surfer"), recordingFallback.surferCalls)
        assertTrue(recordingFallback.systemDefaultCalls.isEmpty())
        assertTrue(sentOpenWaveform().isEmpty())
    }

    /**
     * S12: a ProcessCanceledException from the surfer start makes `fallBack` abort: no system-default retry, no notification.
     * Only that is locked; the exception type that leaves `fallBack` is not observable from here.
     */
    fun testS12SurferPceAbortsWithoutSystemDefaultOrNotification() {
        assertSurferStartFailureAborts(ProcessCanceledException())
    }

    /** S12b: same as S12 with a plain [java.util.concurrent.CancellationException] (not a PCE). Same black-box limit. */
    fun testS12bSurferCancellationAbortsWithoutSystemDefaultOrNotification() {
        assertSurferStartFailureAborts(java.util.concurrent.CancellationException("x"))
    }

    private fun assertSurferStartFailureAborts(failure: Exception) {
        RtlumeWaveformOpener.testSurferResolver = { _, _ -> "/fake/surfer" }
        recordingFallback.surferFailure = failure
        val root = startClient()
        enableEmbedded()
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.ELIGIBLE }
        inject(dead())
        RtlumeWaveformOpener.openWaveform(project, vcdPathIn(root))
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected the surfer call; surferCalls=${recordingFallback.surferCalls}" },
            { recordingFallback.surferCalls.isNotEmpty() },
            15,
        )
        settle()
        assertEquals(1, recordingFallback.surferCalls.size)
        assertTrue("systemDefault=${recordingFallback.systemDefaultCalls}", recordingFallback.systemDefaultCalls.isEmpty())
        assertTrue("notifications=${contents()}", notifications.isEmpty())
    }

    // ---- a throwing fallback layer must not swallow the notification (S2c) ----

    private fun waitForCallsAndNotification(expected: String, calls: () -> Boolean) {
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected fallback and '$expected'; fallback=${recordingFallback.total}, notifications=${contents()}" },
            { calls() && contents().any { it.contains(expected) } },
            15,
        )
        settle()
    }

    /** T1: the external viewer fails to start (invalid path): fall back to the system default, notification still sent. */
    fun testT1ExternalViewerFailureFallsBackToSystemDefaultAndNotifies() {
        val root = startClient(withFakeViewer = true)
        RtlumeSettings.getInstance().externalWaveformViewerPath = "/opt/some-viewer"
        recordingFallback.externalFailure = com.intellij.execution.ExecutionException("viewer failed to start (test)")
        inject(dead())
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        waitForCallsAndNotification("lost its WCP connection") { recordingFallback.systemDefaultCalls.isNotEmpty() }
        assertEquals(listOf(path to "/opt/some-viewer"), recordingFallback.externalViewerCalls)
        assertEquals(listOf(path), recordingFallback.systemDefaultCalls)
        assertEquals("notifications=${contents()}", 1, notifications.filter { it.content.contains("lost its WCP connection") }.size)
    }

    /** T2: the system default fails too: only logged, notification sent, the queue lock is released. */
    fun testT2SystemDefaultFailureStillNotifiesAndReleasesLock() {
        val root = startClient(withFakeViewer = true)
        recordingFallback.systemDefaultFailure = IllegalStateException("system default failed (test)")
        inject(dead())
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        waitForCallsAndNotification("lost its WCP connection") { recordingFallback.systemDefaultCalls.isNotEmpty() }
        assertEquals(listOf(path), recordingFallback.systemDefaultCalls)
        assertEquals("notifications=${contents()}", 1, notifications.filter { it.content.contains("lost its WCP connection") }.size)
        waitForLockReleased()
        assertFalse(RtlumeWaveformOpener.lockForTest(project).isLocked)
    }

    /** T3: embedded path (G6 setup), system default fails: the link-lost notification is still sent once. */
    fun testT3EmbeddedSystemDefaultFailureStillNotifies() {
        recordingFallback.systemDefaultFailure = IllegalStateException("system default failed (test)")
        val root = startClient()
        enableEmbedded()
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.ELIGIBLE }
        inject(dead())
        RtlumeWaveformOpener.openWaveform(project, vcdPathIn(root))
        waitForCallsAndNotification("lost its connection") { recordingFallback.systemDefaultCalls.isNotEmpty() }
        assertEquals(1, recordingFallback.systemDefaultCalls.size)
        assertEquals("notifications=${contents()}", 1, notifications.filter { it.content.contains("lost its connection") }.size)
    }

    /** T4: G14 setup (unsupported host), system default fails: link-lost and JCEF notifications both appear. */
    fun testT4UnsupportedHostSystemDefaultFailureStillNotifiesBoth() {
        recordingFallback.systemDefaultFailure = IllegalStateException("system default failed (test)")
        val root = startClient(withFakeViewer = true)
        enableEmbedded(host = UnsupportedHost)
        inject(dead())
        RtlumeWaveformOpener.openWaveform(project, vcdPathIn(root))
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected link-lost and JCEF notifications; fallback=${recordingFallback.total}, notifications=${contents()}" },
            { recordingFallback.total > 0 && contents().any { it.contains("lost its WCP connection") } && contents().any { it.contains("JCEF") } },
            15,
        )
        settle()
        assertEquals(1, recordingFallback.systemDefaultCalls.size)
        assertEquals("notifications=${contents()}", 1, notifications.filter { it.content.contains("lost its WCP connection") }.size)
        assertTrue("notifications=${contents()}", contents().any { it.contains("JCEF") })
    }

    /** T5: surfer fails, then the system default fails: nothing leaves fallBack, the notification is sent once. */
    fun testT5SurferThenSystemDefaultFailureStillNotifies() {
        RtlumeWaveformOpener.testSurferResolver = { _, _ -> "/fake/surfer" }
        recordingFallback.surferFailure = com.intellij.execution.ExecutionException("surfer failed to start (test)")
        recordingFallback.systemDefaultFailure = IllegalStateException("system default failed (test)")
        val path = openBlockedG6()
        assertEquals(listOf(path to "/fake/surfer"), recordingFallback.surferCalls)
        assertEquals(listOf(path), recordingFallback.systemDefaultCalls)
        assertEquals("notifications=${contents()}", 1, notifications.filter { it.content.contains("lost its connection") }.size)
    }

    /** T6: a ProcessCanceledException from the external viewer layer aborts: no system default, no notification. */
    fun testT6ExternalViewerPceAbortsWithoutSystemDefaultOrNotification() {
        assertExternalViewerFailureAborts(ProcessCanceledException())
    }

    /** T6b: same as T6 with a plain [java.util.concurrent.CancellationException]. */
    fun testT6bExternalViewerCancellationAbortsWithoutSystemDefaultOrNotification() {
        assertExternalViewerFailureAborts(java.util.concurrent.CancellationException("x"))
    }

    private fun assertExternalViewerFailureAborts(failure: Exception) {
        RtlumeSettings.getInstance().externalWaveformViewerPath = "/opt/some-viewer"
        recordingFallback.externalFailure = failure
        val root = startClient()
        enableEmbedded()
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.ELIGIBLE }
        inject(dead())
        RtlumeWaveformOpener.openWaveform(project, vcdPathIn(root))
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected the external viewer call; externalViewerCalls=${recordingFallback.externalViewerCalls}" },
            { recordingFallback.externalViewerCalls.isNotEmpty() },
            15,
        )
        settle()
        assertEquals(1, recordingFallback.externalViewerCalls.size)
        assertTrue("systemDefault=${recordingFallback.systemDefaultCalls}", recordingFallback.systemDefaultCalls.isEmpty())
        assertTrue("notifications=${contents()}", notifications.isEmpty())
        // The cancellation still leaves withLock. This wait, and the same one in the system-default cancellation tests, guard
        // "the lock is released when an exception leaves the critical section".
        waitForLockReleased()
    }

    private fun waitForLockReleased() {
        PlatformTestUtil.waitWithEventsDispatching(
            { "lock still held" },
            { !RtlumeWaveformOpener.lockForTest(project).isLocked },
            15,
        )
    }

    /** T7: legacy blocked, external viewer path set; the external viewer fails and the system default fails too: one call each, one link-lost notification. */
    fun testT7ExternalViewerThenSystemDefaultFailureStillNotifiesOnce() {
        val root = startClient(withFakeViewer = true)
        RtlumeSettings.getInstance().externalWaveformViewerPath = "/opt/some-viewer"
        recordingFallback.externalFailure = com.intellij.execution.ExecutionException("viewer failed to start (test)")
        recordingFallback.systemDefaultFailure = IllegalStateException("system default failed (test)")
        inject(dead())
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        waitForCallsAndNotification("lost its WCP connection") { recordingFallback.systemDefaultCalls.isNotEmpty() }
        assertEquals(listOf(path to "/opt/some-viewer"), recordingFallback.externalViewerCalls)
        assertEquals(listOf(path), recordingFallback.systemDefaultCalls)
        assertEquals("notifications=${contents()}", 1, notifications.filter { it.content.contains("lost its WCP connection") }.size)
    }

    /** T8: no external viewer, no surfer; a ProcessCanceledException from the system default layer aborts: one call, no notification, lock released. */
    fun testT8SystemDefaultPceAbortsWithoutNotification() {
        assertSystemDefaultFailureAborts(ProcessCanceledException())
    }

    /** T8b: same as T8 with a plain [java.util.concurrent.CancellationException]. */
    fun testT8bSystemDefaultCancellationAbortsWithoutNotification() {
        assertSystemDefaultFailureAborts(java.util.concurrent.CancellationException("x"))
    }

    private fun assertSystemDefaultFailureAborts(failure: Exception) {
        val root = startClient(withFakeViewer = true)
        recordingFallback.systemDefaultFailure = failure
        inject(dead())
        RtlumeWaveformOpener.openWaveform(project, vcdPathIn(root))
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected the system default call; systemDefaultCalls=${recordingFallback.systemDefaultCalls}" },
            { recordingFallback.systemDefaultCalls.isNotEmpty() },
            15,
        )
        settle()
        assertEquals(1, recordingFallback.systemDefaultCalls.size)
        assertTrue("notifications=${contents()}", notifications.isEmpty())
        waitForLockReleased()
    }

    // ---- embedded path ----

    fun testG6EmbeddedEligibleDeadFallsBackWithLinkLost() {
        val root = startClient()
        enableEmbedded()
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.ELIGIBLE }
        inject(dead())
        assertBlocked(vcdPathIn(root), "lost its connection")
    }

    fun testG7EmbeddedEligibleAwaitingFallsBackWithNotConnected() {
        val root = startClient()
        enableEmbedded()
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.ELIGIBLE }
        inject(awaiting())
        assertBlocked(vcdPathIn(root), "hasn't connected")
    }

    fun testG8EmbeddedEligibleLinkedSends() {
        val root = startClient()
        enableEmbedded()
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.ELIGIBLE }
        inject(linked())
        assertSends(vcdPathIn(root), 1)
        assertTrue("no notification expected: ${contents()}", notifications.isEmpty())
    }

    /** A1/A4: the first embedded send moves FRESH to AWAITING, so the second open is blocked. */
    fun testG9EmbeddedFreshSendsOnceThenBlocks() {
        val root = startClient()
        enableEmbedded()
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.ELIGIBLE }
        val s = fresh()
        inject(s)
        val path = vcdPathIn(root)
        assertSends(path, 1)
        assertEquals(SlangWcpSentinel.State.AWAITING, s.state)
        assertBlocked(path, "hasn't connected", alreadySent = 1)
    }

    // ---- branches that don't send must not touch the sentinel (A2) ----

    fun testG10LegacyViewerUnavailableKeepsFresh() {
        val root = startClient(missingViewer = true)
        val s = fresh()
        inject(s)
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected fallback and the viewer-unavailable notification; notifications=${contents()}" },
            { recordingFallback.total > 0 && contents().any { it.contains("couldn't start a WCP waveform viewer") } },
            15,
        )
        settle()
        assertTrue(sentOpenWaveform().isEmpty())
        assertEquals(SlangWcpSentinel.State.FRESH, s.state)
    }

    fun testG11EmbeddedBrokenKeepsFresh() {
        val root = startClient()
        enableEmbedded()
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.BROKEN }
        val s = fresh()
        inject(s)
        assertBlocked(vcdPathIn(root), "lost its connection")
        assertEquals(SlangWcpSentinel.State.FRESH, s.state)
    }

    fun testG12EmbeddedStuckKeepsFresh() {
        val root = startClient()
        enableEmbedded()
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.STUCK }
        val s = fresh()
        inject(s)
        assertBlocked(vcdPathIn(root), "couldn't be used")
        assertEquals(SlangWcpSentinel.State.FRESH, s.state)
    }

    /** Verdict not ELIGIBLE (no Surfer dist): the state says ELIGIBLE but the verdict decides FAILED. */
    fun testG13EmbeddedNotEligibleVerdictKeepsFresh() {
        val root = startClient()
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.ELIGIBLE }
        val s = fresh()
        inject(s)
        assertBlocked(vcdPathIn(root), "couldn't be used")
        assertEquals(SlangWcpSentinel.State.FRESH, s.state)
    }

    // ---- the JCEF notice at the tail survives a blocked open (M26) ----

    fun testG14LegacyDeadWithUnsupportedHostStillNotifiesJcef() {
        val root = startClient(withFakeViewer = true)
        enableEmbedded(host = UnsupportedHost)
        inject(dead())
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected link-lost and JCEF notifications; fallback=${recordingFallback.total}, notifications=${contents()}" },
            { recordingFallback.total > 0 && contents().any { it.contains("lost its WCP connection") } && contents().any { it.contains("JCEF") } },
            15,
        )
        settle()
        assertTrue(sentOpenWaveform().isEmpty())
        assertEquals(listOf(path), recordingFallback.systemDefaultCalls)
    }
}
