package dev.rtlume.run.waveform.embedded

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.ExtensionTestUtil
import dev.rtlume.RtlumePlatformTestCase
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Like [RtlumeWcpBridgeServiceTest], never calls `prepareLaunch()` or `openViewer()` (they would start the app-level
 * HTTP server inside the test JVM).
 */
class EmbeddedHostAdapterTest : RtlumePlatformTestCase() {

    private class RecordingHost(private val failure: Throwable? = null) : EmbeddedWaveformHost {
        val shown = CopyOnWriteArrayList<Project>()
        val attempts = AtomicInteger()
        override fun isSupported(): Boolean = true
        override fun show(project: Project) {
            attempts.incrementAndGet()
            if (failure != null) throw failure
            shown.add(project)
        }
    }

    private fun mask(vararg hosts: EmbeddedWaveformHost) {
        ExtensionTestUtil.maskExtensions(EmbeddedWaveformHost.EP_NAME, hosts.toList(), testRootDisposable)
    }

    private fun collectNotifications(block: () -> Unit): List<Notification> {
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
            block()
        } finally {
            Disposer.dispose(disposable)
        }
        return notifications
    }

    // H1
    fun testRequestShowReachesHostWithProject() {
        val fake = RecordingHost()
        mask(fake)
        EmbeddedHostAdapter(project).requestShow()
        assertEquals(listOf(project), fake.shown.toList())
    }

    // H2
    fun testRequestShowWithoutHostDoesNotThrow() {
        mask()
        EmbeddedHostAdapter(project).requestShow()
    }

    // H3
    fun testRequestShowSwallowsLinkageError() {
        val fake = RecordingHost(NoClassDefFoundError("jcef"))
        mask(fake)
        EmbeddedHostAdapter(project).requestShow()
        assertEquals(1, fake.attempts.get())
    }

    // H3b
    fun testRequestShowSwallowsRuntimeException() {
        val fake = RecordingHost(IllegalStateException("boom"))
        mask(fake)
        EmbeddedHostAdapter(project).requestShow()
        assertEquals(1, fake.attempts.get())
    }

    // H3c
    fun testRequestShowRethrowsProcessCanceled() {
        val fake = RecordingHost(ProcessCanceledException())
        mask(fake)
        try {
            EmbeddedHostAdapter(project).requestShow()
            fail("ProcessCanceledException was swallowed")
        } catch (_: ProcessCanceledException) {
        }
        assertEquals(1, fake.attempts.get())
    }

    // H3d
    fun testRequestShowSkipsDisposedProject() {
        val fake = RecordingHost()
        mask(fake)
        // Only isDisposed is consulted before the guard returns.
        val p = java.lang.reflect.Proxy.newProxyInstance(
            Project::class.java.classLoader,
            arrayOf(Project::class.java),
        ) { _, m, _ -> if (m.name == "isDisposed") true else throw AssertionError("unexpected Project." + m.name) } as Project
        EmbeddedHostAdapter(p).requestShow()
        assertEquals(0, fake.attempts.get())
    }

    // H4
    fun testLinkLostNeitherShowsNorNotifies() {
        val fake = RecordingHost()
        mask(fake)
        val notifications = collectNotifications {
            EmbeddedHostAdapter(project).linkLost(WcpTcpSession.CloseReason.EOF)
        }
        assertEquals(0, fake.attempts.get())
        assertTrue(notifications.toString(), notifications.isEmpty())
    }

    // H5
    fun testViewerNotReadyNotifiesWithRestartAction() {
        val notifications = collectNotifications {
            EmbeddedHostAdapter(project).viewerNotReady()
        }
        assertEquals(1, notifications.size)
        assertEquals(NotificationType.WARNING, notifications.single().type)
        assertTrue(notifications.single().content.contains("30 seconds"))
        assertEquals(listOf("Restart slang-server"), notifications.single().actions.map { it.templateText })
    }

    // H6
    fun testGetInstanceInstallsAdapterOnce() {
        val first = RtlumeWcpBridgeService.getInstance(project)
        val adapter = first.bridge.host
        assertTrue(adapter.toString(), adapter is EmbeddedHostAdapter)
        val second = RtlumeWcpBridgeService.getInstance(project)
        assertSame(first, second)
        assertSame(adapter, second.bridge.host)
    }
}
