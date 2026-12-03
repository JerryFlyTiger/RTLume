package dev.rtlume.run.waveform

import com.google.gson.JsonPrimitive
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.RtlumeFakeServerLspTestCase
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.eclipse.lsp4j.ExecuteCommandParams

private fun ExecuteCommandParams.stringArguments(): List<String> = arguments.map { (it as JsonPrimitive).asString }

/**
 * PLAN.md §4 M5c spec 5's "假 server" scenario, on the same
 * [dev.rtlume.lsp.RtlumeFakeLspServer] seam as M2/M3a's fake-server tests.
 * The hard rule under test: `slang.openWaveform` must be sent when (and
 * only when) the viewer named by the effective `wcpCommand` can actually
 * start.
 */
class RtlumeWaveformOpenerFakeServerTest : RtlumeFakeServerLspTestCase() {

    private class RecordingFallback : RtlumeWaveformOpener.Fallback {
        // Written on the opener's pooled thread, read on the EDT (M26 problem A).
        val externalViewerCalls = CopyOnWriteArrayList<Pair<String, String>>()
        val systemDefaultCalls = CopyOnWriteArrayList<String>()
        val surferCalls = CopyOnWriteArrayList<Pair<String, String>>()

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

    private val recordingFallback = RecordingFallback()

    override fun setUp() {
        super.setUp()
        RtlumeWaveformOpener.fallback = recordingFallback
        RtlumeWaveformOpener.testSurferResolver = { _, _ -> null }
        // Never let this machine's real ~/.slang/server.json leak into a test.
        RtlumeWaveformOpener.homeDir = null
    }

    override fun tearDown() {
        try {
            RtlumeWaveformOpener.testSurferResolver = null
            RtlumeWaveformOpener.fallback = object : RtlumeWaveformOpener.Fallback {
                override fun openWithExternalViewer(path: String, viewerPath: String) {}
                override fun openWithSystemDefault(path: String) {}
                override fun openWithSurfer(path: String, surferPath: String) {}
            }
            RtlumeWaveformOpener.homeDir = System.getProperty("user.home")
            RtlumeSettings.getInstance().slangServerPath = ""
        } finally {
            super.tearDown()
        }
    }

    /**
     * Stacks of the other threads that are inside dev.rtlume. code; "rtlumeThreads=none" if there are none.
     * Each stack is the top 8 frames plus every later dev.rtlume. frame; skipped runs of frames show as "...".
     */
    private fun rtlumeThreadStacks(): String {
        val self = Thread.currentThread()
        val found = Thread.getAllStackTraces().entries
            .filter { (t, frames) -> t !== self && frames.any { it.className.startsWith("dev.rtlume.") } }
        if (found.isEmpty()) return "rtlumeThreads=none"
        return found.joinToString("\n", prefix = "rtlumeThreads:\n") { (t, frames) ->
            val lines = mutableListOf<String>()
            var skipping = false
            frames.forEachIndexed { i, f ->
                if (i < 8 || f.className.startsWith("dev.rtlume.")) {
                    lines += "    at $f"
                    skipping = false
                } else if (!skipping) {
                    lines += "    ..."
                    skipping = true
                }
            }
            "  ${t.name}:\n" + lines.joinToString("\n")
        }
    }

    private fun writeLocalWcpCommand(root: com.intellij.openapi.vfs.VirtualFile, wcpCommand: String) {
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
        return script
    }

    /**
     * PLAN.md §4 M5c 第 1 輪冷讀 item 6: [RtlumeWaveformOpener.timedOut] is the
     * pure decision behind the "slang-server may be stuck" notification -
     * split out so it's testable without actually waiting out the real
     * 10-second send timeout.
     */
    fun testTimedOutIsTrueOnlyAtOrPastTheTimeout() {
        assertFalse(RtlumeWaveformOpener.timedOut(elapsedMillis = 9_999, timeoutMillis = 10_000))
        assertTrue(RtlumeWaveformOpener.timedOut(elapsedMillis = 10_000, timeoutMillis = 10_000))
        assertTrue(RtlumeWaveformOpener.timedOut(elapsedMillis = 15_000, timeoutMillis = 10_000))
    }

    fun testViewerAvailableSendsOpenWaveformWithAbsolutePath() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val fakeViewer = createFakeViewerScript()
        writeLocalWcpCommand(psiFile.virtualFile.parent, "${fakeViewer.absolutePath} {}")

        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val vcdPath = File(psiFile.virtualFile.parent.path, "wave.vcd").absolutePath
        RtlumeWaveformOpener.openWaveform(project, vcdPath)

        try {
            PlatformTestUtil.waitWithEventsDispatching(
                "expected slang.openWaveform to be sent once the viewer resolved",
                { fakeServer.executeCommandRequests.any { it.command == "slang.openWaveform" } },
                15,
            )
            val request = fakeServer.executeCommandRequests.single { it.command == "slang.openWaveform" }
            assertEquals(listOf(vcdPath), request.stringArguments())
            assertTrue(recordingFallback.externalViewerCalls.isEmpty())
            assertTrue(recordingFallback.systemDefaultCalls.isEmpty())
        } finally {
            fakeViewer.delete()
        }
    }

    fun testViewerUnavailableNeverSendsOpenWaveformAndFallsBack() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val missingViewer = File.createTempFile("rtlume-missing-viewer", "").also { it.delete() }
        writeLocalWcpCommand(psiFile.virtualFile.parent, missingViewer.absolutePath)

        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val vcdPath = File(psiFile.virtualFile.parent.path, "wave.vcd").absolutePath
        RtlumeWaveformOpener.openWaveform(project, vcdPath)

        PlatformTestUtil.waitWithEventsDispatching(
            "expected the fallback opener to be invoked",
            { recordingFallback.systemDefaultCalls.isNotEmpty() || recordingFallback.externalViewerCalls.isNotEmpty() },
            15,
        )
        // Give any (incorrect) async send a chance to land before asserting absence.
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        Thread.sleep(500)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertTrue(
            "slang.openWaveform must never be sent when the viewer can't be resolved",
            fakeServer.executeCommandRequests.none { it.command == "slang.openWaveform" },
        )
        assertEquals(listOf(vcdPath), recordingFallback.systemDefaultCalls)
    }

    /**
     * PLAN.md §4 M5c 第 2 輪冷讀 item 1: a viewer that would resolve but whose
     * `wcpCommand` has a brace shape other than a bare `{}` (here `{0}`,
     * mirroring `fmt::format`'s indexed-argument syntax) must never send
     * `slang.openWaveform` - see [RtlumeWaveformViewer.bracesAreConservativelyValid].
     */
    fun testBadBraceShapeNeverSendsOpenWaveformEvenWhenViewerExecutableExists() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val fakeViewer = createFakeViewerScript()
        writeLocalWcpCommand(psiFile.virtualFile.parent, "${fakeViewer.absolutePath} {0}")

        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val vcdPath = File(psiFile.virtualFile.parent.path, "wave.vcd").absolutePath
        RtlumeWaveformOpener.openWaveform(project, vcdPath)

        try {
            PlatformTestUtil.waitWithEventsDispatching(
                "expected the fallback opener to be invoked",
                { recordingFallback.systemDefaultCalls.isNotEmpty() || recordingFallback.externalViewerCalls.isNotEmpty() },
                15,
            )
            // Give any (incorrect) async send a chance to land before asserting absence.
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(500)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

            assertTrue(
                "slang.openWaveform must never be sent for a non-bare-'{}' wcpCommand",
                fakeServer.executeCommandRequests.none { it.command == "slang.openWaveform" },
            )
            assertEquals(listOf(vcdPath), recordingFallback.systemDefaultCalls)
        } finally {
            fakeViewer.delete()
        }
    }

    /**
     * PLAN.md §4 M5c 第 1 輪冷讀 item 2, at the opener level: the workspace
     * layer names a viewer that resolves, but the local layer has a trailing
     * comma - valid for slang-server's yyjson, unparseable for us. slang-server
     * would use the local layer's command; we can't know it, so we must not
     * send. Guards [RtlumeWaveformOpener] actually honouring
     * `Resolution.unreadableConfigFile` (the resolver tests alone don't).
     */
    fun testUnreadableLocalLayerNeverSendsEvenWhenAnEarlierLayerResolves() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val root = psiFile.virtualFile.parent
        val fakeViewer = createFakeViewerScript()
        WriteAction.runAndWait<RuntimeException> {
            val slangDir = VfsUtil.createDirectoryIfMissing(root, ".slang")
            val workspaceConf = slangDir.findChild("server.json") ?: slangDir.createChildData(this, "server.json")
            workspaceConf.setBinaryContent("{\n  \"wcpCommand\": \"${fakeViewer.absolutePath} {}\"\n}\n".toByteArray())
            val localDir = VfsUtil.createDirectoryIfMissing(root, ".slang/local")
            val localConf = localDir.findChild("server.json") ?: localDir.createChildData(this, "server.json")
            localConf.setBinaryContent("{\n  \"wcpCommand\": \"not-installed-viewer {}\",\n}\n".toByteArray())
        }

        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val vcdPath = File(root.path, "wave.vcd").absolutePath
        RtlumeWaveformOpener.openWaveform(project, vcdPath)

        try {
            PlatformTestUtil.waitWithEventsDispatching(
                "expected the fallback opener to be invoked",
                { recordingFallback.systemDefaultCalls.isNotEmpty() || recordingFallback.externalViewerCalls.isNotEmpty() },
                15,
            )
            // Give any (incorrect) async send a chance to land before asserting absence.
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(500)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

            assertTrue(
                "slang.openWaveform must never be sent when a config layer can't be read",
                fakeServer.executeCommandRequests.none { it.command == "slang.openWaveform" },
            )
            assertEquals(listOf(vcdPath), recordingFallback.systemDefaultCalls)
        } finally {
            fakeViewer.delete()
        }
    }

    /**
     * PLAN.md §4 M5c 第 2 輪冷讀 item 2: [RtlumeWaveformOpener]'s "no running
     * LSP client" branch (distinct from "viewer unavailable") is only
     * reachable when the viewer itself *would* resolve but there's no
     * running client to send to - unlike [testViewerUnavailableNeverSendsOpenWaveformAndFallsBack],
     * no fake server is installed here at all. PLAN.md §4 M5c 第 3 輪冷讀
     * item 2: without pinning [RtlumeSettings.slangServerPath] to a path
     * that's guaranteed not to exist, "no running client" would instead be
     * this test's own PATH-found `slang-server` racing to start for real
     * (also present in CI) - the "no client" premise would depend on timing,
     * not be guaranteed.
     */
    fun testNoRunningClientNotifiesTheNoRunningClientReasonNotViewerUnavailable() {
        val missingSlangServerPath = File(myFixture.tempDirFixture.tempDirPath, "does-not-exist").absolutePath
        RtlumeSettings.getInstance().slangServerPath = missingSlangServerPath
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val fakeViewer = createFakeViewerScript()
        writeLocalWcpCommand(psiFile.virtualFile.parent, "${fakeViewer.absolutePath} {}")
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)

        val vcdPath = File(psiFile.virtualFile.parent.path, "wave.vcd").absolutePath
        val notifications = CopyOnWriteArrayList<Notification>()
        val disposable = Disposer.newDisposable()
        try {
            project.messageBus.connect(disposable).subscribe(
                Notifications.TOPIC,
                object : Notifications {
                    override fun notify(notification: Notification) {
                        notifications.add(notification)
                    }
                },
            )

            RtlumeWaveformOpener.openWaveform(project, vcdPath)
            // Waiting on this specific content (not just notifications.isNotEmpty())
            // matters here: the guaranteed-missing slangServerPath this test just
            // pinned also makes configureFromExistingVirtualFile's own real
            // auto-start attempt fail, on its own pooled thread, with an unrelated
            // "slang-server not found" notification - a second, uncontrolled
            // notification racing this one.
            // The message is a Supplier; each part rules something out (M26 problem A):
            // - fallback called, notification missing: the opener got past the fallback, so the
            //   notification was not sent in or before notifyNoRunningLspClientForWaveform.
            // - fallback not called: the opener never reached it; see client states and stacks.
            // - not even "slang-server not found": fileOpened did not finish either, likely a JVM stall.
            PlatformTestUtil.waitWithEventsDispatching(
                {
                    val base = "expected the 'no running client' notification to fire"
                    runCatching {
                        "$base; notifications=${notifications.map { it.content }}, " +
                            "systemDefaultCalls=${recordingFallback.systemDefaultCalls}, " +
                            "externalViewerCalls=${recordingFallback.externalViewerCalls}, " +
                            "clientStates=${
                                LspClientManager.getInstance(project)
                                    .getClients(RtlumeLspIntegrationProvider::class.java).map { it.state }
                            }, ${rtlumeThreadStacks()}"
                    }.getOrElse { "$base; diagnostics failed: $it" }
                },
                { notifications.any { it.content.contains("no running slang-server connection") } },
                15,
            )

            assertEquals(listOf(vcdPath), recordingFallback.systemDefaultCalls)
            assertEquals(
                "expected exactly one 'no running client' notification; notifications.size may " +
                    "still be 2 because of the unrelated 'slang-server not found' notification above",
                1,
                notifications.count { it.content.contains("no running slang-server connection") },
            )
        } finally {
            Disposer.dispose(disposable)
            fakeViewer.delete()
        }
    }
}
