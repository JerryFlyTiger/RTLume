package dev.rtlume.lsp

import com.intellij.notification.Notification
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientDescriptor
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspIntegrationProvider
import com.intellij.testFramework.replaceService
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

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
        RtlumeSettings.getInstance().darkfieldLspPath = ""
        RtlumeSettings.getInstance().darkfieldUvmSrcPath = ""
        LspClientManager.getInstance(project).stopClients(RtlumeLspIntegrationProvider::class.java)
        RtlumeLspNotificationState.getInstance(project).reset()
    }

    override fun tearDown() {
        try {
            RtlumeSettings.getInstance().slangServerPath = ""
            RtlumeSettings.getInstance().darkfieldLspPath = ""
            RtlumeSettings.getInstance().darkfieldUvmSrcPath = ""
            LspClientManager.getInstance(project).stopClients(RtlumeLspIntegrationProvider::class.java)
            RtlumeLspNotificationState.getInstance(project).reset()
            realTempDir.deleteRecursively()
        } finally {
            super.tearDown()
        }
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

    /**
     * PLAN.md M27: `shouldNotify` records the dedup key before the
     * notification is built and sent; if sending throws (typically a
     * `ProcessCanceledException`), the key must be released again or the
     * reason never notifies again. Runs every dedup entry point through
     * throw -> retry (must notify) -> third call (must be deduped).
     */
    fun testDedupKeyIsReleasedWhenSendingThrows() {
        val p = project
        val entries: List<Pair<String, () -> Unit>> = listOf(
            "notifyServerNotFound" to { RtlumeLspNotifications.notifyServerNotFound(p, "/does/not/exist") },
            "notifyDarkfieldNotFound" to {
                RtlumeLspNotifications.notifyDarkfieldNotFound(p, RtlumeDarkfieldPathResolver.Field.DARKFIELD_LSP, "/nope")
            },
            "notifyCompilationSourceFileMissing" to { RtlumeLspNotifications.notifyCompilationSourceFileMissing(p, "/nope.f") },
            "notifyPersonalDefinesWriteFailed" to { RtlumeLspNotifications.notifyPersonalDefinesWriteFailed(p, "bad json") },
            "notifyFormatExecutableNotFound" to { RtlumeLspNotifications.notifyFormatExecutableNotFound(p, "/nope") },
            "notifyLintExecutableNotFound" to { RtlumeLspNotifications.notifyLintExecutableNotFound(p, "/nope") },
            "notifyVerilatorNotFound" to { RtlumeLspNotifications.notifyVerilatorNotFound(p, "/nope") },
            "notifyVerilatorNeedsBuildFile" to { RtlumeLspNotifications.notifyVerilatorNeedsBuildFile(p) },
            "notifyVerilatorLintFailed" to { RtlumeLspNotifications.notifyVerilatorLintFailed(p, "boom") },
            "notifyWaveformViewerUnavailable" to { RtlumeLspNotifications.notifyWaveformViewerUnavailable(p) },
            "notifyNoRunningLspClientForWaveform" to { RtlumeLspNotifications.notifyNoRunningLspClientForWaveform(p) },
            "notifyEmbeddedViewerUnsupported" to { RtlumeLspNotifications.notifyEmbeddedViewerUnsupported(p) },
        )
        assertEquals("expected all 12 dedup entry points to be covered", 12, entries.size)

        val testThread = Thread.currentThread()
        val injected: List<Pair<String, () -> Throwable>> = listOf(
            "ProcessCanceledException" to { ProcessCanceledException() },
            "IllegalStateException" to { IllegalStateException("injected") },
            "AssertionError" to { AssertionError("injected") },
        )

        for ((exName, makeThrowable) in injected) {
            for ((name, call) in entries) {
                val label = "$name/$exName"
                val state = RtlumeLspNotificationState.getInstance(project)
                state.reset()
                assertTrue("$label: sentinel key must be free", state.shouldNotify("sentinel-$name"))
                val thrown = makeThrowable()
                val original = NotificationGroupManager.getInstance()
                val failNext = java.util.concurrent.atomic.AtomicBoolean(true)
                // A Notifications.TOPIC subscriber's PCE is swallowed by the message bus (verified), so the
                // exception is injected at the service layer instead: first getNotificationGroup throws.
                val failingOnce = Proxy.newProxyInstance(
                    NotificationGroupManager::class.java.classLoader,
                    arrayOf(NotificationGroupManager::class.java),
                ) { proxy, method, args ->
                    when (method.name) {
                        "equals" -> return@newProxyInstance proxy === args?.get(0)
                        "hashCode" -> return@newProxyInstance System.identityHashCode(proxy)
                        "toString" -> return@newProxyInstance "failing-once-notification-group-manager"
                    }
                    if (method.name == "getNotificationGroup" && Thread.currentThread() === testThread &&
                        failNext.compareAndSet(true, false)
                    ) {
                        throw thrown
                    }
                    try {
                        method.invoke(original, *(args ?: emptyArray()))
                    } catch (e: java.lang.reflect.InvocationTargetException) {
                        throw e.targetException
                    }
                } as NotificationGroupManager
                val replaceDisposable = Disposer.newDisposable()
                try {
                    ApplicationManager.getApplication().replaceService(
                        NotificationGroupManager::class.java,
                        failingOnce,
                        replaceDisposable,
                    )
                    val notifications = collectNotifications {
                        var propagated: Throwable? = null
                        try {
                            call()
                        } catch (e: Throwable) {
                            propagated = e
                        }
                        assertNotNull("$label: expected the injected exception to propagate", propagated)
                        assertSame("$label: the injected exception must be rethrown unchanged", thrown, propagated)
                        call()
                    }
                    assertEquals("$label: retry after a failed send must notify", 1, notifications.size)
                    val third = collectNotifications { call() }
                    assertEquals("$label: third call must be deduped", 0, third.size)
                    assertFalse("$label: sentinel key must stay held", state.shouldNotify("sentinel-$name"))
                } finally {
                    Disposer.dispose(replaceDisposable)
                }
                val after = NotificationGroupManager.getInstance()
                assertFalse(
                    "$label: NotificationGroupManager must be restored, not the proxy",
                    Proxy.isProxyClass(after.javaClass),
                )
            }
        }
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
            RtlumeLspNotifications.notifyServerShutdownUnexpectedly(project, "slang-server")
            RtlumeLspNotifications.notifyServerShutdownUnexpectedly(project, "slang-server")
        }
        assertEquals(2, notifications.size)
    }

    /**
     * PLAN.md §4 M2: [RtlumeLspClientDescriptor.lspServerListener]'s
     * `serverStopped` can run on a background thread after the project has
     * already closed (`LspClientImpl.kt:257-263`'s `AlreadyDisposedException`
     * path from a project closing mid-initialize). Every public function
     * must guard on [Project.isDisposed] instead of letting `project.service()`
     * throw `AlreadyDisposedException` uncaught on that thread.
     *
     * A dynamic proxy (rather than a real disposed [Project], which needs a
     * full heavy-fixture project lifecycle to construct and tear down) is
     * enough here: each function must return right after checking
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
        RtlumeLspNotifications.notifyServerShutdownUnexpectedly(disposedProject, "slang-server")
        RtlumeLspNotifications.notifyDarkfieldNotFound(disposedProject, RtlumeDarkfieldPathResolver.Field.DARKFIELD_LSP, "/does/not/exist")
        RtlumeLspNotifications.notifyServerNotFound(disposedProject, "/does/not/exist")
        RtlumeLspNotifications.notifyVerilatorNotFound(disposedProject, "/does/not/exist")
        RtlumeLspNotifications.notifyVerilatorNeedsBuildFile(disposedProject)
        RtlumeLspNotifications.notifyVerilatorLintFailed(disposedProject, "x")
        RtlumeLspNotifications.notifyCompilationSourceFileMissing(disposedProject, "/does/not/exist.f")
        RtlumeLspNotifications.notifyPersonalDefinesWriteFailed(disposedProject, "x")
        RtlumeLspNotifications.notifyFormatExecutableNotFound(disposedProject, "/does/not/exist")
        RtlumeLspNotifications.notifyLintExecutableNotFound(disposedProject, "/does/not/exist")
        RtlumeLspNotifications.notifyWaveformViewerUnavailable(disposedProject)
        RtlumeLspNotifications.notifyNoRunningLspClientForWaveform(disposedProject)
        RtlumeLspNotifications.notifyEmbeddedWcpLinkLost(disposedProject)
        RtlumeLspNotifications.notifyWaveformViewerLinkLost(disposedProject)
        RtlumeLspNotifications.notifyWaveformViewerNotConnected(disposedProject)
        RtlumeLspNotifications.notifyWaveformRequestFailed(disposedProject)
        RtlumeLspNotifications.notifyEmbeddedViewerFailedToStart(disposedProject)
        RtlumeLspNotifications.notifyEmbeddedViewerNotReady(disposedProject)
        RtlumeLspNotifications.notifyEmbeddedViewerUnsupported(disposedProject)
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

    fun testVerilatorNotFoundNotifiesOnceAndDistinguishesConfiguredPathFromPath() {
        val configured = collectNotifications {
            RtlumeLspNotifications.notifyVerilatorNotFound(project, "/does/not/exist")
            RtlumeLspNotifications.notifyVerilatorNotFound(project, "/does/not/exist")
        }
        assertEquals("expected exactly one notification despite two calls (dedup)", 1, configured.size)
        assertTrue(configured.single().content.contains("/does/not/exist"))
        assertTrue(configured.single().actions.any { it.templateText == "Configure…" })

        RtlumeLspNotificationState.getInstance(project).reset()
        val onPath = collectNotifications { RtlumeLspNotifications.notifyVerilatorNotFound(project, "") }
        assertEquals(1, onPath.size)
        assertTrue(onPath.single().content.contains("on PATH"))
        assertFalse(onPath.single().content.contains("configured verilator path"))
    }

    fun testVerilatorNeedsBuildFileNotifiesOnceWithProjectSettingsAction() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyVerilatorNeedsBuildFile(project)
            RtlumeLspNotifications.notifyVerilatorNeedsBuildFile(project)
        }
        assertEquals(1, notifications.size)
        assertTrue(notifications.single().content.contains("Verilator lint needs a build file (.f)"))
        assertTrue(notifications.single().actions.any { it.templateText == "Open project settings" })
    }

    fun testVerilatorLintFailedNotifiesOnceAndEscapesHtml() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyVerilatorLintFailed(project, "Cannot find <file> & more")
            RtlumeLspNotifications.notifyVerilatorLintFailed(project, "Cannot find <file> & more")
        }
        assertEquals(1, notifications.size)
        val content = notifications.single().content
        assertTrue(content, content.contains("Cannot find &lt;file&gt; &amp; more"))
        assertFalse(content, content.contains("<file>"))
        assertTrue(notifications.single().actions.any { it.templateText == "Open project settings" })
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

    // Real filesystem (the light fixture's temp dir is in-memory; the resolver uses java.io.File).
    private val realTempDir: File by lazy { java.nio.file.Files.createTempDirectory("rtlume-darkfield-notif-test").toFile() }

    private fun fakeExecutable(name: String): File =
        File(realTempDir, name).apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }

    /** Runs the real [RtlumeLspIntegrationProvider.fileOpened]; returns the started descriptor (if any) and notifications. */
    private fun openFileWithDarkfieldSettings(): Pair<LspClientDescriptor?, List<Notification>> {
        // A real, found slang-server so the Darkfield branch is reached (it is only consulted after slang resolves).
        RtlumeSettings.getInstance().slangServerPath = fakeExecutable("fake-slang-server").absolutePath
        val svFile = myFixture.addFileToProject("top.sv", "module top; endmodule").virtualFile
        var started: LspClientDescriptor? = null
        val starter = object : LspIntegrationProvider.LspClientStarter {
            override fun ensureClientStarted(descriptor: LspClientDescriptor) {
                started = descriptor
            }
        }
        val notifications = collectNotifications { RtlumeLspIntegrationProvider().fileOpened(project, svFile, starter) }
        return started to notifications
    }

    fun testDarkfieldNotFoundNotifiesOnceNamingFieldAndValue() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyDarkfieldNotFound(project, RtlumeDarkfieldPathResolver.Field.DARKFIELD_LSP, "/bad/df")
            RtlumeLspNotifications.notifyDarkfieldNotFound(project, RtlumeDarkfieldPathResolver.Field.DARKFIELD_LSP, "/bad/df")
        }
        assertEquals("expected dedup to one notification", 1, notifications.size)
        val content = notifications.single().content
        assertTrue(content.contains("darkfield-lsp path"))
        assertTrue(content.contains("/bad/df"))
        assertTrue(notifications.single().actions.any { it.templateText == "Configure…" })
    }

    fun testDarkfieldNotFoundDoesNotShareDedupWithServerNotFound() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyServerNotFound(project, "/bad/slang")
            RtlumeLspNotifications.notifyDarkfieldNotFound(project, RtlumeDarkfieldPathResolver.Field.UVM_SRC, "/bad/uvm")
        }
        assertEquals(2, notifications.size)
    }

    fun testFileOpenedDoesNotStartClientWhenDarkfieldPathIsInvalid() {
        val bad = File(realTempDir, "no-darkfield").absolutePath
        RtlumeSettings.getInstance().darkfieldLspPath = bad
        val (started, notifications) = openFileWithDarkfieldSettings()
        assertNull("client must not start (nor fall back to slang-server)", started)
        assertEquals(1, notifications.size)
        assertTrue(notifications.single().content.contains("darkfield-lsp path"))
        assertTrue(notifications.single().content.contains(bad))
    }

    fun testFileOpenedDoesNotStartClientWhenDarkfieldUvmDirIsInvalid() {
        val bad = File(realTempDir, "no-uvm").absolutePath
        RtlumeSettings.getInstance().darkfieldLspPath = fakeExecutable("fake-darkfield-lsp").absolutePath
        RtlumeSettings.getInstance().darkfieldUvmSrcPath = bad
        val (started, notifications) = openFileWithDarkfieldSettings()
        assertNull(started)
        assertEquals(1, notifications.size)
        assertTrue(notifications.single().content.contains("UVM source directory"))
        assertTrue(notifications.single().content.contains(bad))
    }

    fun testFileOpenedStartsClientWithDarkfieldWhenConfigured() {
        val exe = fakeExecutable("fake-darkfield-lsp")
        RtlumeSettings.getInstance().darkfieldLspPath = exe.absolutePath
        val (started, notifications) = openFileWithDarkfieldSettings()
        assertTrue(notifications.isEmpty())
        val descriptor = started as RtlumeLspClientDescriptor
        assertEquals(RtlumeDarkfieldPathResolver.Resolution.Found(exe.canonicalPath, null), descriptor.darkfield)
        // The slang-server handed to darkfield-lsp is the one slang resolution found.
        assertEquals(
            listOf("--slang-server", File(RtlumeSettings.getInstance().slangServerPath).absolutePath),
            descriptor.createCommandLine().parametersList.list,
        )
    }

    fun testFileOpenedPassesUvmSrcDirToDarkfield() {
        val exe = fakeExecutable("fake-darkfield-lsp")
        val uvmDir = File(realTempDir, "uvm-src").apply { mkdirs() }
        RtlumeSettings.getInstance().darkfieldLspPath = exe.absolutePath
        RtlumeSettings.getInstance().darkfieldUvmSrcPath = uvmDir.absolutePath
        val (started, notifications) = openFileWithDarkfieldSettings()
        assertTrue(notifications.isEmpty())
        val descriptor = started as RtlumeLspClientDescriptor
        // The provider must hand the resolved UVM dir through, not just the lsp path.
        assertEquals(
            listOf(
                "--slang-server",
                File(RtlumeSettings.getInstance().slangServerPath).absolutePath,
                "--uvm-src",
                uvmDir.canonicalPath,
            ),
            descriptor.createCommandLine().parametersList.list,
        )
    }

    fun testBadSlangPathWinsOverBadDarkfieldPath() {
        val badSlang = File(realTempDir, "no-slang").absolutePath
        val badDarkfield = File(realTempDir, "no-darkfield").absolutePath
        RtlumeSettings.getInstance().slangServerPath = badSlang
        RtlumeSettings.getInstance().darkfieldLspPath = badDarkfield
        val svFile = myFixture.addFileToProject("top.sv", "module top; endmodule").virtualFile
        var started: LspClientDescriptor? = null
        val starter = object : LspIntegrationProvider.LspClientStarter {
            override fun ensureClientStarted(descriptor: LspClientDescriptor) {
                started = descriptor
            }
        }
        val notifications = collectNotifications { RtlumeLspIntegrationProvider().fileOpened(project, svFile, starter) }
        assertNull(started)
        assertEquals(1, notifications.size)
        assertTrue(notifications.single().content.contains(badSlang))
        // (the temp dir's own name contains "darkfield", so match the bad value and the field wording instead)
        assertFalse(notifications.single().content.contains("no-darkfield"))
        assertFalse(notifications.single().content.contains("darkfield-lsp"))
    }

    fun testFileOpenedStartsPlainClientWhenDarkfieldBlank() {
        RtlumeSettings.getInstance().darkfieldUvmSrcPath = "/ignored/without/darkfield"
        val (started, notifications) = openFileWithDarkfieldSettings()
        assertTrue(notifications.isEmpty())
        assertNull((started as RtlumeLspClientDescriptor).darkfield)
    }

    fun testUnexpectedShutdownNotificationNamesDarkfieldLsp() {
        val descriptor = RtlumeLspClientDescriptor(
            project,
            "/opt/slang-server",
            darkfield = RtlumeDarkfieldPathResolver.Resolution.Found("/opt/darkfield-lsp", null),
        )
        val notifications = collectNotifications { descriptor.lspServerListener.serverStopped(false) }
        assertEquals(1, notifications.size)
        val content = notifications.single().content
        assertTrue(content.startsWith("darkfield-lsp stopped unexpectedly"))
        assertTrue("darkfield variant hints at the slang-server path", content.contains("check the slang-server path too"))
    }

    fun testUnexpectedShutdownNotificationNamesSlangServerWithoutDarkfieldHint() {
        val descriptor = RtlumeLspClientDescriptor(project, "/opt/slang-server")
        val notifications = collectNotifications { descriptor.lspServerListener.serverStopped(false) }
        assertEquals(1, notifications.size)
        val content = notifications.single().content
        assertTrue(content.startsWith("slang-server stopped unexpectedly"))
        assertFalse(content.contains("darkfield-lsp"))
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

    // N1
    fun testEmbeddedWcpLinkLostOffersRestartActionNotDeduplicated() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyEmbeddedWcpLinkLost(project)
        }
        assertEquals(1, notifications.size)
        assertTrue(notifications.single().content.contains("lost its connection"))
        assertTrue(notifications.single().actions.any { it.templateText == "Restart slang-server" })
        val twice = collectNotifications {
            RtlumeLspNotifications.notifyEmbeddedWcpLinkLost(project)
            RtlumeLspNotifications.notifyEmbeddedWcpLinkLost(project)
        }
        assertEquals(2, twice.size)
    }

    // M33 S2a
    fun testWaveformViewerLinkLostOffersRestartActionNotDeduplicated() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyWaveformViewerLinkLost(project)
        }
        assertEquals(1, notifications.size)
        assertEquals(NotificationType.WARNING, notifications.single().type)
        assertTrue(notifications.single().content.contains("lost its WCP connection"))
        assertTrue(notifications.single().actions.any { it.templateText == "Restart slang-server" })
        val twice = collectNotifications {
            RtlumeLspNotifications.notifyWaveformViewerLinkLost(project)
            RtlumeLspNotifications.notifyWaveformViewerLinkLost(project)
        }
        assertEquals(2, twice.size)
    }

    // M33 S2b1
    fun testWaveformRequestFailedOffersRestartActionNotDeduplicated() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyWaveformRequestFailed(project)
        }
        assertEquals(1, notifications.size)
        assertEquals(NotificationType.WARNING, notifications.single().type)
        assertTrue(notifications.single().content.contains("Couldn't send the waveform request"))
        assertTrue(notifications.single().actions.any { it.templateText == "Restart slang-server" })
        val twice = collectNotifications {
            RtlumeLspNotifications.notifyWaveformRequestFailed(project)
            RtlumeLspNotifications.notifyWaveformRequestFailed(project)
        }
        assertEquals(2, twice.size)
    }

    // M33 S2a
    fun testWaveformViewerNotConnectedOffersRestartActionNotDeduplicated() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyWaveformViewerNotConnected(project)
        }
        assertEquals(1, notifications.size)
        assertEquals(NotificationType.WARNING, notifications.single().type)
        assertTrue(notifications.single().content.contains("hasn't connected"))
        assertTrue(notifications.single().actions.any { it.templateText == "Restart slang-server" })
        val twice = collectNotifications {
            RtlumeLspNotifications.notifyWaveformViewerNotConnected(project)
            RtlumeLspNotifications.notifyWaveformViewerNotConnected(project)
        }
        assertEquals(2, twice.size)
    }

    // N2
    fun testEmbeddedViewerFailedToStartOffersRestartActionNotDeduplicated() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyEmbeddedViewerFailedToStart(project)
        }
        assertEquals(1, notifications.size)
        assertTrue(notifications.single().content.contains("couldn't be used"))
        assertTrue(notifications.single().actions.any { it.templateText == "Restart slang-server" })
        val twice = collectNotifications {
            RtlumeLspNotifications.notifyEmbeddedViewerFailedToStart(project)
            RtlumeLspNotifications.notifyEmbeddedViewerFailedToStart(project)
        }
        assertEquals(2, twice.size)
    }

    // N4
    fun testEmbeddedViewerNotReadyOffersRestartActionNotDeduplicated() {
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyEmbeddedViewerNotReady(project)
        }
        assertEquals(1, notifications.size)
        assertEquals(NotificationType.WARNING, notifications.single().type)
        assertTrue(notifications.single().content.contains("30 seconds"))
        assertEquals(listOf("Restart slang-server"), notifications.single().actions.map { it.templateText })
        val twice = collectNotifications {
            RtlumeLspNotifications.notifyEmbeddedViewerNotReady(project)
            RtlumeLspNotifications.notifyEmbeddedViewerNotReady(project)
        }
        assertEquals(2, twice.size)
    }

    // N3
    fun testEmbeddedViewerUnsupportedNotifiesOncePerReset() {
        RtlumeLspNotificationState.getInstance(project).reset()
        val notifications = collectNotifications {
            RtlumeLspNotifications.notifyEmbeddedViewerUnsupported(project)
            RtlumeLspNotifications.notifyEmbeddedViewerUnsupported(project)
        }
        assertEquals(1, notifications.size)
        assertTrue(notifications.single().content.contains("JCEF"))
        RtlumeLspNotificationState.getInstance(project).reset()
        val again = collectNotifications {
            RtlumeLspNotifications.notifyEmbeddedViewerUnsupported(project)
        }
        assertEquals(1, again.size)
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
