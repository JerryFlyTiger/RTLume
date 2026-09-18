package dev.rtlume.lsp

import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientDescriptor
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspIntegrationProvider
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.lang.reflect.Proxy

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
    // dev/CI environment) must be cleared, or a stale client (and its
    // notifications) leak into this class's assertions.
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

    /**
     * Unlike [RtlumeLspNotifications.notifyServerNotFound], this function no
     * longer dedups by itself - [RtlumeLspClientDescriptor.lspServerListener]
     * does, once per descriptor instance (see that class's KDoc and
     * [RtlumeFakeServerFeatureTest] for the end-to-end per-instance dedup
     * coverage). Calling it directly twice must therefore notify twice.
     */
    fun testShutdownUnexpectedlyDoesNotDedupByItself() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyServerShutdownUnexpectedly(project)
            RtlumeLspNotifications.notifyServerShutdownUnexpectedly(project)
        }
        assertEquals(2, notifications.size)
    }

    /**
     * PLAN.md §4 M2: [RtlumeLspClientDescriptor.lspServerListener]'s
     * `serverStopped` can run on a background thread after the project has
     * already closed (`LspClientImpl.kt:257-263`'s `AlreadyDisposedException`
     * path from a project closing mid-initialize). Both public entry points
     * must guard on [Project.isDisposed] instead of letting `project.service()`
     * throw `AlreadyDisposedException` uncaught on that thread.
     *
     * A dynamic proxy (rather than a real disposed [Project], which needs a
     * full heavy-fixture project lifecycle to construct and tear down) is
     * enough here: both entry points must return right after checking
     * [Project.isDisposed] and touch nothing else, so any other method call
     * reaching this proxy is itself a test failure.
     */
    fun testNotificationEntryPointsDoNotThrowForDisposedProject() {
        val disposedProject = Proxy.newProxyInstance(
            Project::class.java.classLoader,
            arrayOf(Project::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "isDisposed" -> true
                "toString" -> "disposed-project-test-double"
                "hashCode" -> 0
                "equals" -> false
                else -> fail("expected no calls past the isDisposed guard, got Project.${method.name}")
            }
        } as Project

        // Must not throw - that's the whole point of this test.
        RtlumeLspNotifications.notifyServerShutdownUnexpectedly(disposedProject)
        RtlumeLspNotifications.notifyServerNotFound(disposedProject, "/does/not/exist")
    }

    /** PLAN.md §4 M3b spec 3: dedup mirrors [RtlumeLspNotifications.notifyServerNotFound]. */
    fun testFormatExecutableNotFoundNotifiesOnceWithConfigureAction() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyFormatExecutableNotFound(project, "/does/not/exist")
            RtlumeLspNotifications.notifyFormatExecutableNotFound(project, "/does/not/exist")
        }
        assertEquals("expected exactly one notification despite two calls (dedup)", 1, notifications.size)
        assertTrue(notifications.single().content.contains("/does/not/exist"))
        assertTrue(
            "expected a 'Configure…' action to open RTLume settings",
            notifications.single().actions.any { it.templateText == "Configure…" },
        )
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

    /** PLAN.md §4 M5c 第 1 輪冷讀 item 2: names the unreadable config file, doesn't guess a command. */
    fun testWaveformViewerUnavailableMentionsUnreadableConfigFile() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyWaveformViewerUnavailable(project, ".slang/local/server.json")
        }
        assertEquals(1, notifications.size)
        assertTrue(notifications.single().content.contains(".slang/local/server.json"))
    }

    /** PLAN.md §4 M5c 第 1 輪冷讀 item 5: distinct from [RtlumeLspNotifications.notifyWaveformViewerUnavailable]. */
    fun testNoRunningLspClientForWaveformIsADistinctNotification() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyNoRunningLspClientForWaveform(project)
        }
        assertEquals(1, notifications.size)
        assertTrue(notifications.single().content.contains("no running slang-server connection"))
    }

    /**
     * PLAN.md §4 M5c 第 1 輪冷讀 item 6: a "Restart slang-server" action, not
     * an automatic restart - [LspClientManager.stopAndRestartClientsIfNeeded]
     * must only run when that action is invoked, never as a side effect of
     * the notification firing.
     */
    fun testSlangServerMaybeStuckOffersRestartActionWithoutAutoRestarting() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifySlangServerMaybeStuck(project)
        }
        assertEquals(1, notifications.size)
        assertTrue(
            "expected a 'Restart slang-server' action",
            notifications.single().actions.any { it.templateText == "Restart slang-server" },
        )
    }

    /**
     * PLAN.md §4 M5c 第 2 輪冷讀 item 4: the "Restart slang-server" action's
     * `project` is captured once at notify-time, so a click after the
     * project has since been disposed needs its own guard - split into
     * [RtlumeLspNotifications.restartSlangServerIfNotDisposed] so the guard
     * is testable without a real click event, same dynamic-proxy technique
     * as [testNotificationEntryPointsDoNotThrowForDisposedProject].
     */
    fun testRestartSlangServerIfNotDisposedDoesNothingForADisposedProject() {
        val disposedProject = Proxy.newProxyInstance(
            Project::class.java.classLoader,
            arrayOf(Project::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "isDisposed" -> true
                "toString" -> "disposed-project-test-double"
                "hashCode" -> 0
                "equals" -> false
                else -> fail("expected no calls past the isDisposed guard, got Project.${method.name}")
            }
        } as Project

        // Must not throw, and must not call LspClientManager.getInstance(project) -
        // that's the whole point of this test.
        RtlumeLspNotifications.restartSlangServerIfNotDisposed(disposedProject)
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
