package dev.rtlume.lsp

import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientDescriptor
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspIntegrationProvider
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.settings.RtlumeSettings
import java.io.File

/**
 * PLAN.md §4 M2 spec 2: a slang-server that can't be started must never
 * fail silently - a notification with a "Configure…" action fires, once per
 * project per reason until settings change (PLAN.md §4 M2 spec 1's Apply
 * handler resets it - see [RtlumeSettingsConfigurable]).
 */
class RtlumeLspNotificationTest : RtlumePlatformTestCase() {

    // The light fixture's project is cached and reused across test methods
    // (and across other RtlumePlatformTestCase-based classes) for speed, so
    // both RtlumeLspNotificationState (a project-level service) and any real
    // client an earlier test's configureByText auto-started (via the
    // plugin.xml-registered provider, since slang-server is on PATH in this
    // dev/CI environment) must be cleared, or they leak into this class's
    // assertions - in particular notifyIfAnyClientShutDownUnexpectedly would
    // see a stale client left by some unrelated earlier test.
    override fun setUp() {
        super.setUp()
        LspClientManager.getInstance(project).stopClients(RtlumeLspIntegrationProvider::class.java)
        RtlumeLspNotificationState.getInstance(project).reset()
    }

    override fun tearDown() {
        try {
            RtlumeSettings.getInstance().slangServerPath = ""
            LspClientManager.getInstance(project).stopClients(RtlumeLspIntegrationProvider::class.java)
            RtlumeLspNotificationState.getInstance(project).reset()
        } finally {
            super.tearDown()
        }
    }

    private fun collectNotifications(block: () -> Unit): List<Notification> {
        val notifications = mutableListOf<Notification>()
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

    fun testServerNotFoundNotifiesOnceWithConfigureAction() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyServerNotFound(project, "/does/not/exist")
            RtlumeLspNotifications.notifyServerNotFound(project, "/does/not/exist")
        }
        assertEquals("expected exactly one notification despite two calls (dedup)", 1, notifications.size)
        assertTrue(notifications.single().content.contains("/does/not/exist"))
        assertTrue(
            "expected a 'Configure…' action to open RTLume settings",
            notifications.single().actions.any { it.templateText == "Configure…" },
        )
    }

    fun testServerNotFoundNotifiesAgainAfterReset() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyServerNotFound(project, "/does/not/exist")
            RtlumeLspNotificationState.getInstance(project).reset()
            RtlumeLspNotifications.notifyServerNotFound(project, "/does/not/exist")
        }
        assertEquals(2, notifications.size)
    }

    fun testShutdownUnexpectedlyNotifiesOnce() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyServerShutdownUnexpectedly(project)
            RtlumeLspNotifications.notifyServerShutdownUnexpectedly(project)
        }
        assertEquals(1, notifications.size)
    }

    fun testFileOpenedDoesNotStartClientWhenConfiguredServerPathIsInvalid() {
        val missingPath = File(myFixture.tempDirFixture.tempDirPath, "does-not-exist").absolutePath
        RtlumeSettings.getInstance().slangServerPath = missingPath
        // addFileToProject (not configureByText/openFile): this test wants to
        // observe exactly one call to fileOpened, its own manual one below.
        // configureByText opens an editor, which also fires the real
        // (plugin.xml-registered) RtlumeLspIntegrationProvider via the
        // platform's own editor-open listener - a second, uncontrolled call.
        val svFile = myFixture.addFileToProject("top.sv", "module top; endmodule").virtualFile

        var startedDescriptor: LspClientDescriptor? = null
        val starter = object : LspIntegrationProvider.LspClientStarter {
            override fun ensureClientStarted(descriptor: LspClientDescriptor) {
                startedDescriptor = descriptor
            }
        }

        val notifications = collectNotifications {
            RtlumeLspIntegrationProvider().fileOpened(project, svFile, starter)
        }

        assertNull("client must not start when the configured server path is invalid", startedDescriptor)
        assertEquals(1, notifications.size)
    }

    fun testFileOpenedIgnoresNonRtlumeFiles() {
        val missingPath = File(myFixture.tempDirFixture.tempDirPath, "does-not-exist").absolutePath
        RtlumeSettings.getInstance().slangServerPath = missingPath
        // addFileToProject (not configureByText/openFile), same reasoning as
        // testFileOpenedDoesNotStartClientWhenConfiguredServerPathIsInvalid:
        // this test wants to observe exactly the manual fileOpened call
        // below and nothing else.
        val txtFile: VirtualFile = myFixture.addFileToProject("notes.txt", "not verilog").virtualFile

        // Reset right before the observed call so nothing earlier in this
        // test can have consumed the "server-not-found" dedup. setUp already
        // resets per test; this keeps the guarantee local to the assertion,
        // since a consumed dedup makes this test pass even with isRtlumeFile
        // broken.
        RtlumeLspNotificationState.getInstance(project).reset()

        val notifications = collectNotifications {
            RtlumeLspIntegrationProvider().fileOpened(
                project,
                txtFile,
                object : LspIntegrationProvider.LspClientStarter {
                    override fun ensureClientStarted(descriptor: LspClientDescriptor) = fail("must not be called for a non-RTLume file")
                },
            )
        }
        assertTrue(notifications.isEmpty())
    }
}
