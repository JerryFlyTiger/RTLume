package dev.rtlume.run.waveform

import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.RtlumeFakeServerLspTestCase
import dev.rtlume.lsp.SlangWcpSentinel
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * M33 S2b1: opens of one project are queued, the opener waits briefly after a send for the sentinel to settle, and
 * a throwing send falls back with a notification. Sentinels are real [SlangWcpSentinel]s injected through
 * `testWcpSentinelSource` and driven with `feed`, scheduled from the fake server's `executeCommandHook`.
 * The legacy path (fake viewer script by absolute path) is used throughout.
 */
class RtlumeWaveformOpenerQueueFakeServerTest : RtlumeFakeServerLspTestCase() {

    private class TimedFallback : RtlumeWaveformOpener.Fallback {
        val calls = CopyOnWriteArrayList<Pair<String, Long>>()
        val surferCalls = CopyOnWriteArrayList<Pair<String, String>>()
        val total: Int get() = calls.size + surferCalls.size

        /** When set, the first call is recorded and then throws; later calls just record. */
        @Volatile
        var throwOnFirst = false

        /** Set just before the throw, so a test can tell the exception path really ran. */
        @Volatile
        var threw = false

        private fun record(path: String) {
            calls.add(path to System.nanoTime())
            if (throwOnFirst && calls.size == 1) {
                threw = true
                throw IllegalStateException("fallback failed (test)")
            }
        }

        override fun openWithExternalViewer(path: String, viewerPath: String) = record(path)

        override fun openWithSystemDefault(path: String) = record(path)

        override fun openWithSurfer(path: String, surferPath: String) {
            surferCalls.add(path to surferPath)
        }
    }

    private val fallbackRecorder = TimedFallback()
    private val notifications = CopyOnWriteArrayList<Notification>()
    private var notificationDisposable: com.intellij.openapi.Disposable? = null
    private var savedFallback: RtlumeWaveformOpener.Fallback? = null
    private var savedPostSendWait: Long? = null
    private val fakeViewers = mutableListOf<File>()
    private val fakeViewerDirs = mutableListOf<File>()
    private var lastViewer: File? = null
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "rtlume-queue-test-scheduler").apply { isDaemon = true }
    }

    override fun setUp() {
        super.setUp()
        savedFallback = RtlumeWaveformOpener.fallback
        savedPostSendWait = RtlumeWaveformOpener.postSendWaitMillis
        RtlumeWaveformOpener.fallback = fallbackRecorder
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
        val viewers = fakeViewers.toList()
        val viewerDirs = fakeViewerDirs.toList()
        val disposable = notificationDisposable
        val originalFallback = savedFallback
        val originalPostSendWait = savedPostSendWait
        var firstFailure: Throwable? = null
        try {
            // Each restore is independent: one failing must not skip the others.
            val restores = listOf<() -> Unit>(
                { scheduler.shutdownNow() },
                {
                    // `isInitialized` is not reachable from a subclass of the lateinit owner, so catch the uninitialized access.
                    try {
                        fakeServer.executeCommandHook = null
                    } catch (_: UninitializedPropertyAccessException) {
                        // setUp never got as far as creating the fake server; nothing to clear.
                    }
                },
                { if (originalFallback != null) RtlumeWaveformOpener.fallback = originalFallback },
                { if (originalPostSendWait != null) RtlumeWaveformOpener.postSendWaitMillis = originalPostSendWait },
                { RtlumeWaveformOpener.testSurferResolver = null },
                { RtlumeWaveformOpener.homeDir = System.getProperty("user.home") },
                { RtlumeWaveformOpener.testWcpSentinelSource = null },
                { RtlumeWaveformOpener.testSendOverride = null },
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
                    super.tearDown()
                } catch (t: Throwable) {
                    // Same pattern as RtlumeFakeServerLspTestCase.tearDown: keep the first failure, suppress later ones.
                    val first = firstFailure
                    if (first == null) throw t
                    first.addSuppressed(t)
                }
            }
        }
    }

    // ---- helpers ----

    /** [viewerNamedSurfer]: the fake viewer script is a file called `surfer` (its own temp dir), so the surfer fallback layer applies. */
    private fun startClient(viewerNamedSurfer: Boolean = false): VirtualFile {
        val viewer = if (viewerNamedSurfer) {
            val dir = java.nio.file.Files.createTempDirectory("rtlume-fake-surfer").toFile()
            dir.deleteOnExit()
            fakeViewerDirs.add(dir)
            File(dir, "surfer")
        } else {
            File.createTempFile("rtlume-fake-viewer", ".sh")
        }
        viewer.writeText("#!/bin/sh\nexit 0\n")
        viewer.setExecutable(true)
        viewer.deleteOnExit()
        fakeViewers.add(viewer)
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val root = psiFile.virtualFile.parent
        WriteAction.runAndWait<RuntimeException> {
            val dir = VfsUtil.createDirectoryIfMissing(root, ".slang/local")
            val file = dir.findChild("server.json") ?: dir.createChildData(this, "server.json")
            file.setBinaryContent("{\n  \"wcpCommand\": \"${viewer.absolutePath} {}\"\n}\n".toByteArray())
        }
        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)
        lastViewer = viewer
        return root
    }

    private fun linked() = SlangWcpSentinel().apply {
        markSent()
        feed("WCP connection established\n")
    }

    private fun inject(sentinel: SlangWcpSentinel?) {
        RtlumeWaveformOpener.testWcpSentinelSource = { sentinel }
    }

    /** Arrival times (nanoTime) of `slang.openWaveform` requests, in order; the optional [onFirst] runs on the first one. */
    private fun recordArrivals(onFirst: () -> Unit = {}): CopyOnWriteArrayList<Long> {
        val arrivals = CopyOnWriteArrayList<Long>()
        val count = AtomicInteger(0)
        fakeServer.executeCommandHook = { params ->
            if (params.command == "slang.openWaveform") {
                arrivals.add(System.nanoTime())
                if (count.getAndIncrement() == 0) onFirst()
            }
        }
        return arrivals
    }

    private fun feedLater(sentinel: SlangWcpSentinel, delayMillis: Long, text: String) {
        scheduler.schedule({ sentinel.feed(text) }, delayMillis, TimeUnit.MILLISECONDS)
    }

    private fun vcdPathIn(root: VirtualFile): String = File(root.path, "wave.vcd").absolutePath

    private fun sentOpenWaveform() = fakeServer.executeCommandRequests.filter { it.command == "slang.openWaveform" }

    private fun contents(): List<String> = notifications.map { it.content }

    private fun settle() {
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        Thread.sleep(500)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected $what; sent=${sentOpenWaveform().size}, fallback=${fallbackRecorder.total}, notifications=${contents()}" },
            condition,
            20,
        )
    }

    private fun ms(fromNanos: Long, toNanos: Long): Long = (toNanos - fromNanos) / 1_000_000L

    // ---- tests ----

    /** slang prints `established` ~150 ms after the first send; the second open must wait for it, not be blocked. */
    fun testQ1SecondOpenWaitsForEstablishedAndSends() {
        val root = startClient()
        val s = SlangWcpSentinel()
        inject(s)
        recordArrivals { feedLater(s, 150, "WCP connection established\n") }
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        RtlumeWaveformOpener.openWaveform(project, path)
        waitFor("two sends") { sentOpenWaveform().size >= 2 || fallbackRecorder.total > 0 }
        settle()
        assertEquals("fallback=${fallbackRecorder.calls}, notifications=${contents()}", 2, sentOpenWaveform().size)
        assertEquals(0, fallbackRecorder.total)
        assertTrue("no notification expected: ${contents()}", notifications.isEmpty())
    }

    /** DEAD seen after the first send: the second open is not sent, falls back and says the link was lost. */
    fun testQ2DeadAfterFirstSendBlocksSecond() {
        val root = startClient()
        val s = linked()
        inject(s)
        recordArrivals { feedLater(s, 100, "WCP server disconnected\n") }
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        RtlumeWaveformOpener.openWaveform(project, path)
        waitFor("fallback and link-lost notification") {
            fallbackRecorder.total > 0 && contents().any { it.contains("lost its WCP connection") }
        }
        settle()
        assertEquals(1, sentOpenWaveform().size)
        assertEquals(listOf(path), fallbackRecorder.calls.map { it.first })
        assertEquals("notifications=${contents()}", 1, notifications.size)
    }

    /** DEAD ends the wait early: the second open decides long before [RtlumeWaveformOpener.postSendWaitMillis]. */
    fun testQ3DeadReturnsEarly() {
        val root = startClient()
        val s = linked()
        inject(s)
        RtlumeWaveformOpener.postSendWaitMillis = 2000
        val arrivals = recordArrivals { feedLater(s, 100, "WCP server disconnected\n") }
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        RtlumeWaveformOpener.openWaveform(project, path)
        waitFor("fallback") { fallbackRecorder.total > 0 }
        val decidedAfterMillis = ms(arrivals.first(), fallbackRecorder.calls.first().second)
        settle()
        assertEquals(1, sentOpenWaveform().size)
        assertTrue("second open decided $decidedAfterMillis ms after the first send; wait was not cut short", decidedAfterMillis < 1500)
    }

    /** Nothing arrives: the wait runs its full length before the second send. */
    fun testQ4WaitsFullBudgetWithoutDead() {
        val root = startClient()
        inject(linked())
        RtlumeWaveformOpener.postSendWaitMillis = 300
        val arrivals = recordArrivals()
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        RtlumeWaveformOpener.openWaveform(project, path)
        waitFor("two sends") { sentOpenWaveform().size >= 2 || fallbackRecorder.total > 0 }
        settle()
        assertEquals(2, sentOpenWaveform().size)
        assertEquals(0, fallbackRecorder.total)
        val gap = ms(arrivals[0], arrivals[1])
        assertTrue("second request arrived only $gap ms after the first", gap >= 250)
        assertTrue("second request arrived $gap ms after the first; the wait ran far past its budget", gap < 300 + 1500)
    }

    /** The send throws (an error response only makes sendRequestSync return null and a dropped connection takes the full timeout, so the send is replaced through testSendOverride). Fallback + notification, no rollback. */
    fun testQ5ThrowingSendFallsBackAndKeepsAwaiting() {
        val root = startClient()
        val s = SlangWcpSentinel()
        inject(s)
        RtlumeWaveformOpener.testSendOverride = { throw IllegalStateException("send failed (test)") }
        RtlumeWaveformOpener.postSendWaitMillis = 2000
        val path = vcdPathIn(root)
        val t0 = System.nanoTime()
        RtlumeWaveformOpener.openWaveform(project, path)
        waitFor("fallback and request-failed notification") {
            fallbackRecorder.total > 0 && contents().any { it.contains("Couldn't send the waveform request") }
        }
        settle()
        assertEquals(listOf(path), fallbackRecorder.calls.map { it.first })
        // From before the first open: the throwing path must not call awaitSettled before it falls back (2000 ms wait).
        // 1800 must stay below this test's postSendWaitMillis (2000): that value is the lower bound of the red side.
        val firstFallbackMillis = ms(t0, fallbackRecorder.calls[0].second)
        assertTrue("first fallback came $firstFallbackMillis ms after the open; the throwing path must not wait first", firstFallbackMillis < 1800)
        assertEquals(SlangWcpSentinel.State.AWAITING, s.state)
        assertTrue("notifications=${contents()}", contents().none { it.contains("hasn't connected") })
        val failed = notifications.filter { it.content.contains("Couldn't send the waveform request") }
        assertEquals(1, failed.size)
        assertTrue(failed.single().actions.any { it.templateText == "Restart slang-server" })

        // Second open: AWAITING was not rolled back (blocked as NOT_CONNECTED, nothing sent) and the lock was released.
        // It must also decide quickly: the throwing path does not call awaitSettled, which would hold the lock 2000 ms.
        // Timed from the first fallback (the last thing the throwing path does), so the settle() pause above is not hidden in the margin.
        val firstDecidedAt = fallbackRecorder.calls[0].second
        RtlumeWaveformOpener.openWaveform(project, path)
        waitFor("second fallback") { fallbackRecorder.total >= 2 }
        val decidedAfterMillis = ms(firstDecidedAt, fallbackRecorder.calls[1].second)
        settle()
        assertEquals(2, fallbackRecorder.total)
        assertEquals(0, sentOpenWaveform().size)
        assertTrue("notifications=${contents()}", contents().any { it.contains("hasn't connected") })
        assertEquals(SlangWcpSentinel.State.AWAITING, s.state)
        // 1800 must stay below this test's postSendWaitMillis (2000): that value is the lower bound of the red side.
        assertTrue("second open decided $decidedAfterMillis ms after the first; the throwing path must not wait", decidedAfterMillis < 1800)
    }

    /** Socket channel (null sentinel): no wait at all. */
    fun testQ6NullSentinelDoesNotWait() {
        val root = startClient()
        inject(null)
        RtlumeWaveformOpener.postSendWaitMillis = 2000
        val path = vcdPathIn(root)
        val start = System.nanoTime()
        RtlumeWaveformOpener.openWaveform(project, path)
        RtlumeWaveformOpener.openWaveform(project, path)
        waitFor("two sends") { sentOpenWaveform().size >= 2 || fallbackRecorder.total > 0 }
        val elapsed = ms(start, System.nanoTime())
        settle()
        assertEquals(2, sentOpenWaveform().size)
        assertEquals(0, fallbackRecorder.total)
        assertTrue("two opens took $elapsed ms; a null sentinel must not wait", elapsed < 1500)
    }

    /** S4: the send-throws path hands resolution down, so the surfer layer applies there too. */
    fun testS4ThrowingSendFallsBackToSurfer() {
        val root = startClient(viewerNamedSurfer = true)
        inject(SlangWcpSentinel())
        RtlumeWaveformOpener.testSurferResolver = { _, _ -> "/fake/surfer" }
        RtlumeWaveformOpener.testSendOverride = { throw IllegalStateException("send failed (test)") }
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        waitFor("surfer fallback and request-failed notification") {
            fallbackRecorder.total > 0 && contents().any { it.contains("Couldn't send the waveform request") }
        }
        settle()
        assertEquals(listOf(path to "/fake/surfer"), fallbackRecorder.surferCalls)
        assertTrue(fallbackRecorder.calls.isEmpty())
    }

    /** S6: as S4 but with the real resolver (no seam): the surfer script is found by its absolute path, independent of PATH. */
    fun testS6ThrowingSendUsesRealResolver() {
        val root = startClient(viewerNamedSurfer = true)
        val script = checkNotNull(lastViewer)
        inject(SlangWcpSentinel())
        RtlumeWaveformOpener.testSurferResolver = null
        RtlumeWaveformOpener.testSendOverride = { throw IllegalStateException("send failed (test)") }
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        waitFor("surfer fallback and request-failed notification") {
            fallbackRecorder.total > 0 && contents().any { it.contains("Couldn't send the waveform request") }
        }
        settle()
        assertEquals(listOf(path to script.absolutePath), fallbackRecorder.surferCalls)
        assertTrue(fallbackRecorder.calls.isEmpty())
    }

    /**
     * The fallback itself throws after the failed send. The "Couldn't send" notification is still posted (it comes
     * before the fallback), and fallBack swallows the exception (logged, not rethrown), so the lock is released and the next open still works.
     */
    fun testQ7ThrowingFallbackStillNotifiesAndReleasesLock() {
        val root = startClient()
        val s = SlangWcpSentinel()
        inject(s)
        // Positive control for the lock seam: the send runs while decideAndOpen holds the lock, so the seam must hand back that very lock.
        var sendHeldSeamLock = false
        RtlumeWaveformOpener.testSendOverride = {
            sendHeldSeamLock = RtlumeWaveformOpener.lockForTest(project).isHeldByCurrentThread
            throw IllegalStateException("send failed (test)")
        }
        fallbackRecorder.throwOnFirst = true
        val path = vcdPathIn(root)
        RtlumeWaveformOpener.openWaveform(project, path)
        waitFor("failed notification and the throwing fallback") {
            fallbackRecorder.total >= 1 && fallbackRecorder.threw && contents().any { it.contains("Couldn't send the waveform request") }
        }
        assertTrue("the first fallback call did not throw; the test does not exercise the exception path", fallbackRecorder.threw)
        assertTrue("lockForTest did not return the lock decideAndOpen holds", sendHeldSeamLock)
        // fallBack swallowed the exception, so decideAndOpen returned normally; the lock must be free again. isLocked, not holdCount: the latter only counts the current thread.
        // This test only guards "after fallBack swallowed an exception inside, the lock is free and the second open runs as usual". The lock is
        // reentrant, so the second open alone would not prove the release; the isLocked wait does. An exception that leaves withLock
        // (cancellation) is guarded by the cancellation tests in the WcpGuard test. The second open also checks the state is not polluted: it still takes
        // NOT_CONNECTED and adds exactly one more fallback.
        waitFor("project lock released") { !RtlumeWaveformOpener.lockForTest(project).isLocked }
        // A second open still runs to the end (NOT_CONNECTED -> fallback).
        RtlumeWaveformOpener.openWaveform(project, path)
        waitFor("second open to finish") { fallbackRecorder.total >= 2 }
        settle()
        assertEquals(2, fallbackRecorder.total)
        assertEquals(1, notifications.count { it.content.contains("Couldn't send the waveform request") })
        assertTrue("notifications=${contents()}", contents().any { it.contains("hasn't connected") })
    }
}
