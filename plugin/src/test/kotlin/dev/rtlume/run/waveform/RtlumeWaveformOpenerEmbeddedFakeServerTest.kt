package dev.rtlume.run.waveform

import com.google.gson.JsonPrimitive
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.RtlumeFakeServerLspTestCase
import dev.rtlume.project.RtlumeProjectPaths
import dev.rtlume.run.waveform.embedded.BridgeState
import dev.rtlume.run.waveform.embedded.EmbeddedTestSupport
import dev.rtlume.run.waveform.embedded.EmbeddedWaveformHost
import dev.rtlume.run.waveform.embedded.SurferDistLocator
import dev.rtlume.run.waveform.embedded.RtlumeWcpBridgeService
import dev.rtlume.settings.RtlumeSettings
import dev.rtlume.settings.RtlumeWaveformViewerMode
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * M32 C2b: [RtlumeWaveformOpener]'s decision when the bridge says this slang-server start went through the
 * embedded viewer. The no-EP case is pinned by [RtlumeWaveformOpenerFakeServerTest], which this file doesn't touch.
 *
 * There is no test for the real (seam-less) bridge read with a launched bridge: `RtlumeWcpBridgeService` starts the
 * app-level HTTP server, whose watchdog thread outlives the test and breaks `EmbeddedLaunchTest`'s thread assertion.
 *
 * O1-O3 ("does not consult `isAvailable` before sending") only discriminate where `surfer` is not on PATH, i.e. on
 * CI: that rule lives in `decideAndOpen`, and on a machine with a real surfer the legacy check passes anyway.
 * [RtlumeWaveformOpenerEmbeddedDecisionTest] pins only the (state, hasClient, verdict) to action mapping.
 *
 * Embedded conditions are set up only after the client is running: with them in place before the start,
 * `EmbeddedLaunch.prepare` would run for real and create the bridge service.
 */
class RtlumeWaveformOpenerEmbeddedFakeServerTest : RtlumeFakeServerLspTestCase() {

    private class RecordingFallback : RtlumeWaveformOpener.Fallback {
        val externalViewerCalls = CopyOnWriteArrayList<Pair<String, String>>()
        val systemDefaultCalls = CopyOnWriteArrayList<String>()
        val surferCalls = CopyOnWriteArrayList<Pair<String, String>>()
        val total: Int get() = externalViewerCalls.size + systemDefaultCalls.size + surferCalls.size

        override fun openWithExternalViewer(path: String, viewerPath: String) {
            externalViewerCalls.add(path to viewerPath)
        }

        override fun openWithSystemDefault(path: String) {
            systemDefaultCalls.add(path)
        }

        override fun openWithSurfer(path: String, surferPath: String) {
            surferCalls.add(path to surferPath)
        }
    }

    private class FakeHost(private val supported: Boolean = true) : EmbeddedWaveformHost {
        val calls = AtomicInteger()

        override fun isSupported(): Boolean {
            calls.incrementAndGet()
            return supported
        }

        override fun show(project: com.intellij.openapi.project.Project) {}
    }

    private val recordingFallback = RecordingFallback()
    private var distDir: Path? = null
    private val notifications = CopyOnWriteArrayList<Notification>()
    private var notificationDisposable: com.intellij.openapi.Disposable? = null
    private var savedMode: RtlumeWaveformViewerMode? = null
    private var savedExternalPath: String? = null
    private var savedSlangPath: String? = null
    private var savedOverride: Path? = null
    private var savedFallback: RtlumeWaveformOpener.Fallback? = null
    private val fakeViewers = mutableListOf<File>()

    override fun setUp() {
        super.setUp()
        val settings = RtlumeSettings.getInstance()
        savedMode = settings.waveformViewerMode
        savedExternalPath = settings.externalWaveformViewerPath
        savedSlangPath = settings.slangServerPath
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
        val disposable = notificationDisposable
        val mode = savedMode
        val external = savedExternalPath
        val slang = savedSlangPath
        val override = savedOverride
        val originalFallback = savedFallback
        try {
            if (originalFallback != null) RtlumeWaveformOpener.fallback = originalFallback
            RtlumeWaveformOpener.testSurferResolver = null
            RtlumeWaveformOpener.homeDir = System.getProperty("user.home")
            RtlumeWaveformOpener.testBridgeStateSource = null
            RtlumeWaveformOpener.testSendOverride = null
            SurferDistLocator.testOverride = override
            val settings = RtlumeSettings.getInstance()
            if (mode != null) settings.waveformViewerMode = mode
            if (external != null) settings.externalWaveformViewerPath = external
            if (slang != null) settings.slangServerPath = slang
        } finally {
            try {
                if (disposable != null) Disposer.dispose(disposable)
                viewers.forEach { it.delete() }
            } finally {
                try {
                    if (dist != null) EmbeddedTestSupport.deleteAndAssertGone(dist)
                } finally {
                    super.tearDown()
                }
            }
        }
    }

    // ---- helpers ----

    private fun writeLocalWcpCommand(root: VirtualFile, wcpCommand: String) {
        WriteAction.runAndWait<RuntimeException> {
            val localConfDir = VfsUtil.createDirectoryIfMissing(root, ".slang/local")
            val file = localConfDir.findChild("server.json") ?: localConfDir.createChildData(this, "server.json")
            file.setBinaryContent("{\n  \"wcpCommand\": \"$wcpCommand\"\n}\n".toByteArray())
        }
    }

    private fun createFakeViewerScript(): File {
        val script = File.createTempFile("rtlume-fake-viewer", ".sh")
        script.writeText("#!/bin/sh\nexit 0\n")
        script.setExecutable(true)
        script.deleteOnExit()
        fakeViewers.add(script)
        return script
    }

    /** Embedded conditions: a host (supported or not, or none), mode, a valid dist. Call after the client runs. */
    private fun enableEmbedded(
        host: EmbeddedWaveformHost? = FakeHost(),
        mode: RtlumeWaveformViewerMode = RtlumeWaveformViewerMode.EMBEDDED_WHEN_AVAILABLE,
    ) {
        RtlumeSettings.getInstance().waveformViewerMode = mode
        val dist = Files.createTempDirectory("rtlume-c2b-dist")
        distDir = dist
        EmbeddedTestSupport.writeDist(dist)
        SurferDistLocator.testOverride = dist
        ExtensionTestUtil.maskExtensions(
            EmbeddedWaveformHost.EP_NAME,
            listOfNotNull<EmbeddedWaveformHost>(host),
            testRootDisposable,
        )
    }

    /** Starts the fake server with a running client; [wcpCommand] (if any) goes into the local layer first. */
    private fun startClient(wcpCommand: String? = null): VirtualFile {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        if (wcpCommand != null) writeLocalWcpCommand(psiFile.virtualFile.parent, wcpCommand)
        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)
        return psiFile.virtualFile.parent
    }

    private fun vcdPathIn(root: VirtualFile): String = File(root.path, "wave.vcd").absolutePath

    /** What the legacy path decides on this machine for the default `wcpCommand` (same root as the Opener's private one). */
    private fun legacyAvailable(): Boolean {
        val root = runCatching { RtlumeProjectPaths.projectRoot(project)?.toNioPath() }.getOrNull()
        return RtlumeWaveformViewer.isAvailable(RtlumeWcpCommandResolver.DEFAULT_WCP_COMMAND, root)
    }

    private fun sentOpenWaveform() = fakeServer.executeCommandRequests.filter { it.command == "slang.openWaveform" }

    private fun settle() {
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        Thread.sleep(500)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    private fun contents(): List<String> = notifications.map { it.content }

    private fun assertSent(vcdPath: String) {
        RtlumeWaveformOpener.openWaveform(project, vcdPath)
        PlatformTestUtil.waitWithEventsDispatching(
            "expected slang.openWaveform to be sent; fallback=${recordingFallback.total}, notifications=${contents()}",
            { sentOpenWaveform().isNotEmpty() || recordingFallback.total > 0 },
            15,
        )
        settle()
        val sent = sentOpenWaveform()
        assertEquals("fallback=${recordingFallback.systemDefaultCalls}, notifications=${contents()}", 1, sent.size)
        assertEquals(listOf(vcdPath), sent.single().arguments.map { (it as JsonPrimitive).asString })
        assertEquals(0, recordingFallback.total)
        assertTrue("no notification expected: ${contents()}", notifications.isEmpty())
    }

    /** Opens, waits for the fallback and for a notification containing [expected]; asserts no send. Returns nothing else. */
    private fun assertFellBackWith(vcdPath: String, expected: String) {
        RtlumeWaveformOpener.openWaveform(project, vcdPath)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected fallback and a '$expected' notification; fallback=${recordingFallback.total}, notifications=${contents()}" },
            { recordingFallback.total > 0 && contents().any { it.contains(expected) } },
            15,
        )
        settle()
        assertTrue("slang.openWaveform must not be sent", sentOpenWaveform().isEmpty())
        assertEquals(listOf(vcdPath), recordingFallback.systemDefaultCalls)
        assertTrue(recordingFallback.surferCalls.isEmpty())
        assertEquals("notifications=${contents()}", 1, notifications.size)
    }

    private fun assertSentWithBridgeState(state: BridgeState) {
        val root = startClient()
        val host = FakeHost()
        enableEmbedded(host)
        RtlumeWaveformOpener.testBridgeStateSource = { state }
        assertSent(vcdPathIn(root))
        assertEquals("host probed once", 1, host.calls.get())
    }

    private fun assertRestartAction(expectedContent: String) {
        val n = notifications.single { it.content.contains(expectedContent) }
        assertTrue(n.actions.any { it.templateText == "Restart slang-server" })
    }

    // ---- tests ----

    fun testO1EligibleSendsOnce() = assertSentWithBridgeState(BridgeState.ELIGIBLE)

    fun testO2ConnectingSends() = assertSentWithBridgeState(BridgeState.CONNECTING)

    fun testO3LinkedSends() = assertSentWithBridgeState(BridgeState.LINKED)

    fun testO4BrokenWithViewerAvailableFallsBackWithLinkLost() {
        val fakeViewer = createFakeViewerScript()
        val root = startClient("${fakeViewer.absolutePath} {}")
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.BROKEN }
        assertFellBackWith(vcdPathIn(root), "lost its connection")
        assertRestartAction("lost its connection")
    }

    // G1: the state is read again after the verdict is computed, and the second value decides.
    fun testR1EligibleThenBrokenFallsBackWithLinkLost() {
        val root = startClient()
        val host = FakeHost()
        enableEmbedded(host)
        val n = AtomicInteger()
        // The second read must come after the verdict (host probe): before it, calls is still 0 and this returns ELIGIBLE.
        RtlumeWaveformOpener.testBridgeStateSource = {
            n.incrementAndGet()
            if (host.calls.get() == 0) BridgeState.ELIGIBLE else BridgeState.BROKEN
        }
        assertFellBackWith(vcdPathIn(root), "lost its connection")
        assertEquals("seam reads", 2, n.get())
        assertEquals("host probed once", 1, host.calls.get())
    }

    fun testR2EligibleThenNoneFallsBackWithFailedToStart() {
        val root = startClient()
        val host = FakeHost()
        enableEmbedded(host)
        val n = AtomicInteger()
        RtlumeWaveformOpener.testBridgeStateSource = {
            n.incrementAndGet()
            if (host.calls.get() == 0) BridgeState.ELIGIBLE else BridgeState.NONE
        }
        assertFellBackWith(vcdPathIn(root), "couldn't be used")
        assertEquals("seam reads", 2, n.get())
        assertEquals("host probed once", 1, host.calls.get())
    }

    fun testO5BrokenWithEmbeddedConditionsFallsBackWithLinkLost() {
        val root = startClient()
        val host = FakeHost()
        enableEmbedded(host)
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.BROKEN }
        assertFellBackWith(vcdPathIn(root), "lost its connection")
        assertRestartAction("lost its connection")
        // G2: BROKEN never looks at the verdict, so the host is not probed.
        assertEquals("host probed", 0, host.calls.get())
    }

    /** S5: an embedded fallback (O5 setup) reaches the surfer layer when the resolver finds surfer. */
    fun testS5EmbeddedFallbackGoesToSurfer() {
        RtlumeWaveformOpener.testSurferResolver = { _, _ -> "/fake/surfer" }
        val root = startClient()
        enableEmbedded(FakeHost())
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.BROKEN }
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected surfer fallback and notification; fallback=${recordingFallback.total}, notifications=${contents()}" },
            { recordingFallback.total > 0 && contents().any { it.contains("lost its connection") } },
            15,
        )
        settle()
        assertEquals(listOf(path to "/fake/surfer"), recordingFallback.surferCalls)
        assertTrue(recordingFallback.systemDefaultCalls.isEmpty())
        assertTrue(recordingFallback.externalViewerCalls.isEmpty())
    }

    fun testO6StuckWithViewerAvailableFallsBackWithCouldntBeUsed() {
        val fakeViewer = createFakeViewerScript()
        val root = startClient("${fakeViewer.absolutePath} {}")
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.STUCK }
        assertFellBackWith(vcdPathIn(root), "couldn't be used")
    }

    fun testO16StuckWithEmbeddedConditionsFallsBackWithoutProbingHost() {
        val root = startClient()
        val host = FakeHost()
        enableEmbedded(host)
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.STUCK }
        assertFellBackWith(vcdPathIn(root), "couldn't be used")
        assertEquals("host probed", 0, host.calls.get())
    }

    fun testO7EligibleStateButCustomWcpCommandFallsBack() {
        val fakeViewer = createFakeViewerScript()
        val root = startClient("${fakeViewer.absolutePath} {}")
        enableEmbedded()
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.ELIGIBLE }
        assertFellBackWith(vcdPathIn(root), "couldn't be used")
    }

    fun testO8LinkedStateButModeExternalFallsBack() {
        val root = startClient()
        enableEmbedded(mode = RtlumeWaveformViewerMode.EXTERNAL)
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.LINKED }
        assertFellBackWith(vcdPathIn(root), "couldn't be used")
    }

    fun testO9EligibleStateButNoHostFallsBack() {
        val root = startClient()
        enableEmbedded(host = null)
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.ELIGIBLE }
        assertFellBackWith(vcdPathIn(root), "couldn't be used")
    }

    fun testO10BrokenWithoutRunningClientReportsNoClientNotLinkLost() {
        RtlumeSettings.getInstance().slangServerPath = File(myFixture.tempDirFixture.tempDirPath, "does-not-exist").absolutePath
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.BROKEN }
        val vcdPath = vcdPathIn(psiFile.virtualFile.parent)

        RtlumeWaveformOpener.openWaveform(project, vcdPath)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected the 'no running client' notification; notifications=${contents()}, fallback=${recordingFallback.total}" },
            { recordingFallback.total > 0 && contents().any { it.contains("no running slang-server connection") } },
            15,
        )
        settle()
        assertEquals(listOf(vcdPath), recordingFallback.systemDefaultCalls)
        assertEquals(1, contents().count { it.contains("no running slang-server connection") })
        assertTrue(contents().none { it.contains("lost its connection") })
    }

    fun testO11NoneStateWithUnsupportedHostNotifiesJcefOnce() {
        val root = startClient()
        enableEmbedded(host = FakeHost(supported = false))
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.NONE }
        val vcdPath = vcdPathIn(root)

        RtlumeWaveformOpener.openWaveform(project, vcdPath)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected one JCEF notification; notifications=${contents()}" },
            { contents().any { it.contains("JCEF") } },
            15,
        )
        // Whether an open sends or falls back depends on this machine's PATH; the oracle computes it the legacy way.
        val avail = legacyAvailable()
        val handled = { sentOpenWaveform().size + recordingFallback.total }
        assertEquals(1, handled())

        RtlumeWaveformOpener.openWaveform(project, vcdPath)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected the second open to be handled; handled=${handled()}" },
            { handled() >= 2 },
            15,
        )
        settle()
        assertEquals(contents().toString(), 1, contents().count { it.contains("JCEF") })
        assertEquals("sent", if (avail) 2 else 0, sentOpenWaveform().size)
        assertEquals("fallback", if (avail) 0 else 2, recordingFallback.total)
    }

    fun testO12NoneStateWithMissingViewerKeepsLegacyResult() {
        val missingViewer = File.createTempFile("rtlume-missing-viewer", "").also { it.delete() }
        val root = startClient(missingViewer.absolutePath)
        enableEmbedded()
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.NONE }
        val vcdPath = vcdPathIn(root)

        RtlumeWaveformOpener.openWaveform(project, vcdPath)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected fallback and the viewer-unavailable notification; fallback=${recordingFallback.total}, notifications=${contents()}" },
            { recordingFallback.total > 0 && contents().any { it.contains("couldn't start a WCP waveform viewer") } },
            15,
        )
        settle()
        assertTrue(sentOpenWaveform().isEmpty())
        assertEquals(listOf(vcdPath), recordingFallback.systemDefaultCalls)
        assertEquals("notifications=${contents()}", 1, notifications.size)
        assertTrue(contents().none { it.contains("lost its connection") || it.contains("couldn't be used") || it.contains("JCEF") })
    }

    fun testO14NoServiceMeansLegacyPathAndNoServiceCreated() {
        val root = startClient()
        enableEmbedded()
        assertNull(project.getServiceIfCreated(RtlumeWcpBridgeService::class.java))
        val vcdPath = vcdPathIn(root)

        RtlumeWaveformOpener.openWaveform(project, vcdPath)
        // Legacy result depends on whether this machine has a real surfer; either way the open is handled.
        PlatformTestUtil.waitWithEventsDispatching(
            "expected the open to be handled by the legacy path",
            { sentOpenWaveform().isNotEmpty() || recordingFallback.total > 0 },
            15,
        )
        settle()
        assertTrue(contents().none { it.contains("lost its connection") || it.contains("couldn't be used") })
        assertNull(project.getServiceIfCreated(RtlumeWcpBridgeService::class.java))
        // The verdict is ELIGIBLE here, but with state NONE only the legacy isAvailable check may decide.
        val avail = legacyAvailable()
        assertEquals("sent", if (avail) 1 else 0, sentOpenWaveform().size)
        assertEquals("fallback", if (avail) 0 else 1, recordingFallback.total)
    }

    // F5: the external-viewer branch of the fallback.
    fun testO15BrokenWithExternalViewerPathUsesIt() {
        val root = startClient()
        enableEmbedded()
        RtlumeSettings.getInstance().externalWaveformViewerPath = "/opt/some-viewer"
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.BROKEN }
        val vcdPath = vcdPathIn(root)

        RtlumeWaveformOpener.openWaveform(project, vcdPath)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected the external viewer fallback; fallback=${recordingFallback.total}, notifications=${contents()}" },
            { recordingFallback.total > 0 && contents().any { it.contains("lost its connection") } },
            15,
        )
        settle()
        assertTrue(sentOpenWaveform().isEmpty())
        assertEquals(listOf(vcdPath to "/opt/some-viewer"), recordingFallback.externalViewerCalls)
        assertTrue(recordingFallback.systemDefaultCalls.isEmpty())
    }

    // ---- S9-S11: every call site of the fallback hands the resolution down, so the surfer layer applies ----

    /** Opens [vcdPath] and expects exactly one `surfer` fallback plus a notification containing [expected]. */
    private fun assertSurferFallback(vcdPath: String, expected: String) {
        RtlumeWaveformOpener.openWaveform(project, vcdPath)
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected surfer fallback and a '$expected' notification; fallback=${recordingFallback.total}, notifications=${contents()}" },
            { recordingFallback.total > 0 && contents().any { it.contains(expected) } },
            15,
        )
        settle()
        assertEquals(listOf(vcdPath to "/fake/surfer"), recordingFallback.surferCalls)
        assertTrue(recordingFallback.systemDefaultCalls.isEmpty())
        assertTrue(recordingFallback.externalViewerCalls.isEmpty())
    }

    /** S9 (embedded `NO_CLIENT` branch): the O10 setup. */
    fun testS9NoClientFallbackGoesToSurfer() {
        RtlumeWaveformOpener.testSurferResolver = { _, _ -> "/fake/surfer" }
        RtlumeSettings.getInstance().slangServerPath = File(myFixture.tempDirFixture.tempDirPath, "does-not-exist").absolutePath
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.BROKEN }
        assertSurferFallback(vcdPathIn(psiFile.virtualFile.parent), "no running slang-server connection")
    }

    /** S10 (embedded `FAILED` branch): the O16 setup. */
    fun testS10FailedFallbackGoesToSurfer() {
        RtlumeWaveformOpener.testSurferResolver = { _, _ -> "/fake/surfer" }
        val root = startClient()
        enableEmbedded(FakeHost())
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.STUCK }
        assertSurferFallback(vcdPathIn(root), "couldn't be used")
    }

    /** S11 (embedded `WcpGuard.SEND` -> `sendOpenWaveform`): the O1 setup, with a send that throws. */
    fun testS11EmbeddedSendFailureGoesToSurfer() {
        RtlumeWaveformOpener.testSurferResolver = { _, _ -> "/fake/surfer" }
        RtlumeWaveformOpener.testSendOverride = { throw IllegalStateException("send failed (test)") }
        val root = startClient()
        enableEmbedded(FakeHost())
        RtlumeWaveformOpener.testBridgeStateSource = { BridgeState.ELIGIBLE }
        assertSurferFallback(vcdPathIn(root), "Couldn't send the waveform request")
    }
}
