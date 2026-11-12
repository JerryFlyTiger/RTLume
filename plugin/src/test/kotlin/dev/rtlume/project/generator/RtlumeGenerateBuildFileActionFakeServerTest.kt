package dev.rtlume.project.generator

import com.google.gson.JsonPrimitive
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import dev.rtlume.exec.RtlumeSharedFakeExecutable
import dev.rtlume.lsp.RtlumeFakeServerLspTestCase
import com.intellij.notification.NotificationType
import dev.rtlume.lsp.RtlumeLspNotificationState
import dev.rtlume.lsp.RtlumeLspNotifications
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeFilelistGenerator
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import org.eclipse.lsp4j.ExecuteCommandParams

/** lsp4j deserializes generic `List<Object>` command arguments as [JsonPrimitive], not raw Strings. */
private fun ExecuteCommandParams.stringArguments(): List<String> = arguments.map { (it as JsonPrimitive).asString }

/** PLAN.md §4 M18 B3a: [GenerateTask] and [RtlumeGenerateBuildFileAction] against fake `bender` / `fusesoc` scripts. */
class RtlumeGenerateBuildFileActionFakeServerTest : RtlumeFakeServerLspTestCase() {

    private val bender = RtlumeSharedFakeExecutable.named("fake-bender-action")
    private val fusesoc = RtlumeSharedFakeExecutable.named("fake-fusesoc-action")
    private lateinit var base: File
    private lateinit var root: Path
    private lateinit var edam: File

    override fun setUp() {
        super.setUp()
        base = Files.createTempDirectory("rtlume-gen action").toFile().canonicalFile
        val fixture = checkNotNull(javaClass.getResource("/m18/probe_0.1.eda.yml")) { "missing m18 fixture" }.readText()
        edam = File(base, "probe.eda.yml").apply { writeText(fixture) }
    }

    override fun tearDown() {
        var failure: Throwable? = null
        fun step(block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                failure?.addSuppressed(t) ?: run { failure = t }
            }
        }
        step {
            RtlumeSettings.getInstance().benderPath = ""
            RtlumeSettings.getInstance().fusesocPath = ""
        }
        step { RtlumeGenerateBuildFileState.getInstance(project).running.set(false) }
        step { File(RtlumeFilelistGenerationRunner.fusesocWorkRoot(project).toString()).deleteRecursively() }
        if (::root.isInitialized) step { File(root.toFile(), ".slang").let { if (it.isFile) it.delete() } }
        step { bender.install("exit 3\n") }
        step { fusesoc.install("exit 3\n") }
        if (::base.isInitialized) {
            step { if (!base.deleteRecursively() || base.exists()) throw AssertionError("couldn't delete $base") }
        }
        try {
            super.tearDown()
        } catch (t: Throwable) {
            failure?.addSuppressed(t) ?: run { failure = t }
        }
        failure?.let { throw it }
    }

    /** Opens a file so the project root exists and the fake-server client is running. */
    private fun startServer() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        root = File(psiFile.virtualFile.parent.path).toPath()
        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)
    }

    private fun task(tool: RtlumeFilelistGenerator, exe: String) =
        GenerateTask(project, tool, exe, root, listOf("sim"), "::probe:0.1", "")

    private fun runTask(t: GenerateTask) {
        try {
            t.run(EmptyProgressIndicator())
            t.onSuccess()
        } finally {
            t.onFinished()
        }
    }

    private fun setBuildFileCount() = fakeServer.executeCommandRequests.count { it.command == "slang.setBuildFile" }

    private fun waitForSetBuildFile(n: Int) = PlatformTestUtil.waitWithEventsDispatching(
        "expected $n slang.setBuildFile request(s), saw ${setBuildFileCount()}",
        { setBuildFileCount() >= n },
        15,
    )

    private fun installBenderOk() = bender.install("printf '%s\\n' \"${root}/a.sv\" \"${root}/b.sv\"\n")

    private fun installFusesocOk() = fusesoc.install(
        """
        wr=; prev=
        for a in "${'$'}@"; do [ "${'$'}prev" = --work-root ] && wr=${'$'}a; prev=${'$'}a; done
        printf '%s' "${'$'}wr" > '${base.path}/work-root.txt'
        cp '${edam.path}' "${'$'}wr/probe_0.1.eda.yml"
        """.trimIndent() + "\n",
    )

    /** Collects the notifications published while [block] runs (same approach as RtlumeProjectSettingsFakeServerTest). */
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

    private fun built(name: String) = File(root.toFile(), ".slang/local/builds/$name")

    fun testBenderSuccessWritesFileUpdatesSettingsAndSendsCommand() {
        startServer()
        installBenderOk()
        runTask(task(RtlumeFilelistGenerator.BENDER, bender.path))

        val f = built("rtlume-bender.f")
        assertTrue(f.path, f.isFile)
        val text = f.readText()
        assertTrue(text, text.contains("${root}/a.sv") && text.contains("${root}/b.sv"))
        val settings = RtlumeProjectSettings.getInstance(project)
        assertEquals(".slang/local/builds/rtlume-bender.f", settings.buildFile)
        assertEquals(RtlumeCompilationSource.BUILD_FILE, settings.compilationSource)
        waitForSetBuildFile(1)
        val req = fakeServer.executeCommandRequests.single { it.command == "slang.setBuildFile" }
        assertEquals(listOf(f.absolutePath), req.stringArguments())
    }

    fun testRegeneratingSamePathResendsCommand() {
        startServer()
        installBenderOk()
        runTask(task(RtlumeFilelistGenerator.BENDER, bender.path))
        waitForSetBuildFile(1)
        assertEquals(1, setBuildFileCount())

        runTask(task(RtlumeFilelistGenerator.BENDER, bender.path))
        waitForSetBuildFile(2)
        assertEquals(2, setBuildFileCount())
    }

    fun testFusesocSuccess() {
        startServer()
        installFusesocOk()
        runTask(task(RtlumeFilelistGenerator.FUSESOC, fusesoc.path))

        val f = built("rtlume-fusesoc.f")
        assertTrue(f.path, f.isFile)
        val settings = RtlumeProjectSettings.getInstance(project)
        assertEquals(".slang/local/builds/rtlume-fusesoc.f", settings.buildFile)
        assertEquals(RtlumeCompilationSource.BUILD_FILE, settings.compilationSource)
        assertEquals(RtlumeFilelistGenerationRunner.fusesocWorkRoot(project).toString(), File(base, "work-root.txt").readText())
        waitForSetBuildFile(1)
        assertEquals(listOf(f.absolutePath), fakeServer.executeCommandRequests.single { it.command == "slang.setBuildFile" }.stringArguments())
    }

    fun testActionUpdate() {
        val settings = RtlumeProjectSettings.getInstance(project)
        val action = RtlumeGenerateBuildFileAction()
        assertEquals(ActionUpdateThread.BGT, action.actionUpdateThread)

        fun presentation(): com.intellij.openapi.actionSystem.Presentation {
            val e = TestActionEvent.createTestEvent(action)
            action.update(e)
            return e.presentation
        }
        settings.filelistGenerator = RtlumeFilelistGenerator.NONE
        assertFalse(presentation().isEnabled)
        settings.filelistGenerator = RtlumeFilelistGenerator.BENDER
        assertTrue(presentation().isEnabled)
        assertTrue(presentation().isVisible)
        settings.filelistGenerator = RtlumeFilelistGenerator.FUSESOC
        assertTrue(presentation().isEnabled)
        settings.filelistGenerator = RtlumeFilelistGenerator.BENDER
        val noProject = TestActionEvent.createTestEvent(action, DataContext.EMPTY_CONTEXT)
        action.update(noProject)
        assertFalse(noProject.presentation.isVisible)
        assertFalse(noProject.presentation.isEnabled)
        RtlumeGenerateBuildFileState.getInstance(project).running.set(true)
        assertFalse(presentation().isEnabled)
    }

    fun testFlagIsClearedByOnFinishedAfterSuccessAndFailure() {
        startServer()
        val flag = RtlumeGenerateBuildFileState.getInstance(project).running

        installBenderOk()
        flag.set(true)
        runTask(task(RtlumeFilelistGenerator.BENDER, bender.path))
        assertFalse("after success", flag.get())
        waitForSetBuildFile(1)

        bender.install("echo boom >&2\nexit 1\n")
        flag.set(true)
        runTask(task(RtlumeFilelistGenerator.BENDER, bender.path))
        assertFalse("after failure", flag.get())
    }

    fun testMissingExecutableEndsAsNotFound() {
        startServer()
        val missing = File(base, "no-such-bender").path
        val settings = RtlumeProjectSettings.getInstance(project)
        val buildFileBefore = settings.buildFile
        val sourceBefore = settings.compilationSource

        val t = task(RtlumeFilelistGenerator.BENDER, missing)
        runTask(t)

        val r = t.result
        assertTrue(r.toString(), r is GenerateResult.ExecutableNotFound)
        assertEquals(missing, (r as GenerateResult.ExecutableNotFound).configuredPath)
        assertEquals(buildFileBefore, settings.buildFile)
        assertEquals(sourceBefore, settings.compilationSource)
        assertEquals(0, setBuildFileCount())
    }

    fun testSuccessResetsNotificationState() {
        startServer()
        val state = RtlumeLspNotificationState.getInstance(project)
        assertTrue(state.shouldNotify("x"))
        assertFalse("precondition: already shown", state.shouldNotify("x"))
        installBenderOk()
        runTask(task(RtlumeFilelistGenerator.BENDER, bender.path))
        assertTrue("reset() must clear the shown reasons", state.shouldNotify("x"))
        waitForSetBuildFile(1)
    }

    fun testWriteFailureEndsAsFailedAndLeavesSettingsAlone() {
        startServer()
        installBenderOk()
        val control = RtlumeFilelistGenerationRunner.runBender(bender.path, root, listOf("sim"))
        assertTrue("control: the fake bender must convert before the blocker exists: $control", control is RtlumeGenerationOutcome.Converted)
        val blocker = File(root.toFile(), ".slang").apply { writeText("not a directory") }
        com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(blocker)
        val settings = RtlumeProjectSettings.getInstance(project)
        val buildFileBefore = settings.buildFile
        val sourceBefore = settings.compilationSource

        val t = task(RtlumeFilelistGenerator.BENDER, bender.path)
        val notifications = collectNotifications { runTask(t) }

        val r = t.result
        assertTrue(r.toString(), r is GenerateResult.Ended && r.outcome is RtlumeGenerationOutcome.Failed)
        val message = ((r as GenerateResult.Ended).outcome as RtlumeGenerationOutcome.Failed).message
        // An empty stderr tail adds no "<br>" to the notification.
        val n = notifications.single()
        assertTrue(n.content, n.content.startsWith("Generate Build File failed: cannot write build file"))
        assertFalse(n.content, n.content.contains("<br>"))
        assertFalse("fell into the generic catch: $message", message.startsWith("unexpected error"))
        assertFalse("the tool failed instead of the write: $message", message.startsWith("bender "))
        assertTrue("write failure message: $message", message.startsWith("cannot write build file"))
        assertEquals(buildFileBefore, settings.buildFile)
        assertEquals(sourceBefore, settings.compilationSource)
        assertEquals(0, setBuildFileCount())
    }

    fun testResendDoesNotBlockTheCallingThread() {
        startServer()
        installBenderOk()
        fakeServer.executeCommandDelaysMillis = mapOf("slang.setBuildFile" to 1500L)
        try {
            val start = System.nanoTime()
            runTask(task(RtlumeFilelistGenerator.BENDER, bender.path))
            val elapsedMillis = (System.nanoTime() - start) / 1_000_000
            assertTrue("run + onSuccess took $elapsedMillis ms: the re-send blocks the caller", elapsedMillis < 1400)
        } finally {
            // Wait for the slowed request even when the timing assertion failed, so tearDown does not hang on it.
            waitForSetBuildFile(1)
            fakeServer.executeCommandDelaysMillis = emptyMap()
            PlatformTestUtil.waitWithEventsDispatching(
                "slowed setBuildFile never finished",
                { fakeServer.executeCommandCompleted.get() >= fakeServer.executeCommandRequests.size },
                15,
            )
        }
    }

    fun testFailedNotifiesWithEscapedStderrTailAndLeavesEverythingAlone() {
        startServer()
        installBenderOk()
        runTask(task(RtlumeFilelistGenerator.BENDER, bender.path))
        waitForSetBuildFile(1)
        val f = built("rtlume-bender.f")
        val contentBefore = f.readText()
        val settings = RtlumeProjectSettings.getInstance(project)
        val buildFileBefore = settings.buildFile
        val sourceBefore = settings.compilationSource

        bender.install(
            "i=1\nwhile [ \$i -le 25 ]; do\n" +
                "  if [ \$i -eq 10 ]; then echo 'stderr-line-10 <b>bold</b>' >&2; else printf 'stderr-line-%02d\\n' \$i >&2; fi\n" +
                "  i=\$((i+1))\ndone\nexit 1\n",
        )
        val t = task(RtlumeFilelistGenerator.BENDER, bender.path)
        val notifications = collectNotifications { runTask(t) }

        val r = t.result
        assertTrue(r.toString(), r is GenerateResult.Ended && r.outcome is RtlumeGenerationOutcome.Failed)
        val message = ((r as GenerateResult.Ended).outcome as RtlumeGenerationOutcome.Failed).message
        val n = notifications.single()
        assertTrue(n.content, n.content.startsWith("Generate Build File failed: "))
        assertEquals(NotificationType.WARNING, n.type)
        assertEquals(RtlumeLspNotifications.GROUP_ID, n.groupId)
        // The message and the 20 kept stderr lines are separated by "<br>" (lines 6..25 of 25 are kept).
        assertTrue(n.content, n.content.contains(StringUtil.escapeXmlEntities(message) + "<br>stderr-line-06<br>stderr-line-07"))
        assertTrue(n.content, n.content.endsWith("stderr-line-24<br>stderr-line-25"))
        assertTrue(n.content, n.content.contains("stderr-line-10 &lt;b&gt;bold&lt;/b&gt;"))
        assertFalse(n.content, n.content.contains("<b>"))
        for (i in 1..5) assertFalse("line $i must be cut off: ${n.content}", n.content.contains("stderr-line-0$i"))
        assertEquals(listOf("Open project settings"), n.actions.map { it.templateText })
        assertEquals(contentBefore, f.readText())
        assertEquals(buildFileBefore, settings.buildFile)
        assertEquals(sourceBefore, settings.compilationSource)
        assertEquals(1, setBuildFileCount())
    }

    fun testFailedMessageIsEscaped() {
        startServer()
        fusesoc.install("exit 1\n")
        // The runner rejects a core starting with '-' and puts it into the message.
        val t = GenerateTask(project, RtlumeFilelistGenerator.FUSESOC, fusesoc.path, root, emptyList(), "-<b>&x", "")
        val notifications = collectNotifications { runTask(t) }

        val r = t.result
        assertTrue(r.toString(), r is GenerateResult.Ended && r.outcome is RtlumeGenerationOutcome.Failed)
        val message = ((r as GenerateResult.Ended).outcome as RtlumeGenerationOutcome.Failed).message
        assertTrue("control: the message must carry the raw core: $message", message.contains("-<b>&x"))
        val n = notifications.single()
        assertTrue(n.content, n.content.contains("-&lt;b&gt;&amp;x"))
        assertFalse(n.content, n.content.contains("<b>"))
        assertFalse(n.content, n.content.contains("&x"))
    }

    fun testNotFoundWithEmptyPathSaysPathAndNamesTheTool() {
        startServer()
        val flag = RtlumeGenerateBuildFileState.getInstance(project).running
        for (tool in listOf(RtlumeFilelistGenerator.BENDER, RtlumeFilelistGenerator.FUSESOC)) {
            val name = if (tool == RtlumeFilelistGenerator.BENDER) "Bender" else "FuseSoC"
            flag.set(true)
            val t = task(tool, "")
            t.result = GenerateResult.ExecutableNotFound("")
            val notifications = collectNotifications { try { t.onSuccess() } finally { t.onFinished() } }
            val n = notifications.single()
            assertEquals("$tool", "$name not found on PATH.", n.content)
            assertEquals(NotificationType.WARNING, n.type)
            assertEquals(RtlumeLspNotifications.GROUP_ID, n.groupId)
            assertEquals("$tool", listOf("Configure…"), n.actions.map { it.templateText })
        }
    }

    fun testMissingExecutableNotifiesForBenderAndFusesoc() {
        startServer()
        val flag = RtlumeGenerateBuildFileState.getInstance(project).running
        for (tool in listOf(RtlumeFilelistGenerator.BENDER, RtlumeFilelistGenerator.FUSESOC)) {
            // '&' in the path proves the configured path is HTML-escaped.
            val missing = File(base, "no-such-&-$tool").path
            flag.set(true)
            val t = task(tool, missing)
            val notifications = collectNotifications { runTask(t) }

            val r = t.result
            assertTrue("$tool: $r", r is GenerateResult.ExecutableNotFound)
            val n = notifications.single()
            val name = if (tool == RtlumeFilelistGenerator.BENDER) "Bender" else "FuseSoC"
            assertTrue("$tool: ${n.content}", n.content.contains("$name not found at"))
            assertTrue("$tool: ${n.content}", n.content.contains(StringUtil.escapeXmlEntities(missing)))
            assertFalse("$tool: ${n.content}", n.content.contains(missing))
            assertEquals(NotificationType.WARNING, n.type)
            assertEquals(RtlumeLspNotifications.GROUP_ID, n.groupId)
            assertEquals("$tool", listOf("Configure…"), n.actions.map { it.templateText })
            assertFalse("$tool: flag must be cleared", flag.get())
        }
    }

    fun testUntrustedProjectNotifiesAndRunsNothing() {
        startServer()
        val settings = RtlumeProjectSettings.getInstance(project)
        val marker = File(base, "ran-untrusted")
        bender.install("touch '${marker.path}'\nexit 1\n")
        fusesoc.install("touch '${marker.path}'\nexit 1\n")
        RtlumeSettings.getInstance().benderPath = bender.path
        RtlumeSettings.getInstance().fusesocPath = fusesoc.path
        val buildFileBefore = settings.buildFile
        val wasTrusted = TrustedProjects.isProjectTrusted(project)
        try {
            TrustedProjects.setProjectTrusted(project, false)
            assertFalse("precondition: project must read as untrusted", TrustedProjects.isProjectTrusted(project))
            for (tool in listOf(RtlumeFilelistGenerator.BENDER, RtlumeFilelistGenerator.FUSESOC)) {
                val name = if (tool == RtlumeFilelistGenerator.BENDER) "Bender" else "FuseSoC"
                settings.filelistGenerator = tool
                val action = RtlumeGenerateBuildFileAction()
                val notifications = collectNotifications { action.actionPerformed(TestActionEvent.createTestEvent(action)) }
                val n = notifications.single()
                assertEquals(
                    "$tool",
                    "RTLume runs $name only in trusted projects: it can execute code from the project " +
                        "(generators, dependency fetches). Trust the project, then run Generate Build File again.",
                    n.content,
                )
                assertEquals(NotificationType.WARNING, n.type)
                assertEquals(RtlumeLspNotifications.GROUP_ID, n.groupId)
                assertTrue(n.actions.isEmpty())
                assertFalse("$tool: the fake tool must not run", marker.exists())
                assertFalse("$tool: flag must not be set", RtlumeGenerateBuildFileState.getInstance(project).running.get())
                assertEquals(buildFileBefore, settings.buildFile)
            }
        } finally {
            TrustedProjects.setProjectTrusted(project, wasTrusted)
        }
    }

    /** Runs the action on [tool]; the caller sets the app's tool paths (and any other settings) beforehand. */
    private fun performAction(tool: RtlumeFilelistGenerator): List<Notification> {
        val settings = RtlumeProjectSettings.getInstance(project)
        settings.filelistGenerator = tool
        settings.fusesocCore = "::probe:0.1"
        val action = RtlumeGenerateBuildFileAction()
        return collectNotifications { action.actionPerformed(TestActionEvent.createTestEvent(action)) }
    }

    fun testActionPerformedRunsTheSelectedToolOnly() {
        startServer()
        val benderMarker = File(base, "bender-ran")
        val fusesocMarker = File(base, "fusesoc-ran")
        val benderArgs = File(base, "bender-args.txt")
        val fusesocArgs = File(base, "fusesoc-args.txt")
        bender.install("touch '${benderMarker.path}'\nprintf '%s\\n' \"${'$'}@\" > '${benderArgs.path}'\nprintf '%s\\n' \"${root}/a.sv\" \"${root}/b.sv\"\n")
        fusesoc.install(
            """
            touch '${fusesocMarker.path}'
            printf '%s\n' "${'$'}@" > '${fusesocArgs.path}'
            wr=; prev=
            for a in "${'$'}@"; do [ "${'$'}prev" = --work-root ] && wr=${'$'}a; prev=${'$'}a; done
            cp '${edam.path}' "${'$'}wr/probe_0.1.eda.yml"
            """.trimIndent() + "\n",
        )
        RtlumeSettings.getInstance().benderPath = bender.path
        RtlumeSettings.getInstance().fusesocPath = fusesoc.path
        val flag = RtlumeGenerateBuildFileState.getInstance(project).running
        val settings = RtlumeProjectSettings.getInstance(project)
        settings.benderTargets = listOf("sim", "fpga")
        settings.fusesocTarget = "tgt"

        val benderNotes = performAction(RtlumeFilelistGenerator.BENDER)
        assertTrue("$benderNotes", benderNotes.isEmpty())
        assertTrue(benderMarker.exists())
        assertContainsRun(benderArgs.readLines(), "-t", "sim", "-t", "fpga")
        assertFalse("fusesoc must not run for BENDER", fusesocMarker.exists())
        assertTrue(built("rtlume-bender.f").isFile)
        assertEquals(".slang/local/builds/rtlume-bender.f", settings.buildFile)
        assertEquals(RtlumeCompilationSource.BUILD_FILE, settings.compilationSource)
        assertFalse("flag cleared", flag.get())
        waitForSetBuildFile(1)

        benderMarker.delete()
        val fusesocNotes = performAction(RtlumeFilelistGenerator.FUSESOC)
        assertTrue("$fusesocNotes", fusesocNotes.isEmpty())
        assertTrue(fusesocMarker.exists())
        assertContainsRun(fusesocArgs.readLines(), "--target", "tgt")
        assertFalse("bender must not run for FUSESOC", benderMarker.exists())
        assertTrue(built("rtlume-fusesoc.f").isFile)
        assertEquals(".slang/local/builds/rtlume-fusesoc.f", settings.buildFile)
        assertFalse("flag cleared", flag.get())
        waitForSetBuildFile(2)
        val sent = fakeServer.executeCommandRequests.filter { it.command == "slang.setBuildFile" }[1]
        assertEquals(listOf(built("rtlume-fusesoc.f").absolutePath), sent.stringArguments())
    }

    /** Asserts [expected] appears as a contiguous run inside [args] (the fakes write one argument per line). */
    private fun assertContainsRun(args: List<String>, vararg expected: String) {
        assertTrue("expected ${expected.toList()} as consecutive arguments in $args", args.windowed(expected.size).any { it == expected.toList() })
    }

    fun testActionPerformedWithFlagSetRunsNothing() {
        startServer()
        val marker = File(base, "ran-flag")
        bender.install("touch '${marker.path}'\nexit 1\n")
        fusesoc.install("touch '${marker.path}'\nexit 1\n")
        RtlumeSettings.getInstance().benderPath = bender.path
        RtlumeSettings.getInstance().fusesocPath = fusesoc.path
        val flag = RtlumeGenerateBuildFileState.getInstance(project).running
        val settings = RtlumeProjectSettings.getInstance(project)
        val buildFileBefore = settings.buildFile
        for (tool in listOf(RtlumeFilelistGenerator.BENDER, RtlumeFilelistGenerator.FUSESOC)) {
            flag.set(true)
            assertTrue("$tool", performAction(tool).isEmpty())
            assertFalse("$tool: the fake tool must not run", marker.exists())
            assertTrue("$tool: someone else's flag must stay set", flag.get())
            assertEquals(buildFileBefore, settings.buildFile)
        }
    }

    fun testActionPerformedNotFoundNotifiesForBenderAndFusesoc() {
        startServer()
        val flag = RtlumeGenerateBuildFileState.getInstance(project).running
        for (tool in listOf(RtlumeFilelistGenerator.BENDER, RtlumeFilelistGenerator.FUSESOC)) {
            val missing = File(base, "no-such-action-$tool").path
            if (tool == RtlumeFilelistGenerator.BENDER) RtlumeSettings.getInstance().benderPath = missing
            else RtlumeSettings.getInstance().fusesocPath = missing
            val name = if (tool == RtlumeFilelistGenerator.BENDER) "Bender" else "FuseSoC"
            val n = performAction(tool).single()
            assertTrue("$tool: ${n.content}", n.content.contains("$name not found at"))
            assertTrue("$tool: ${n.content}", n.content.contains(missing))
            assertEquals("$tool", listOf("Configure\u2026"), n.actions.map { it.templateText })
            assertFalse("$tool: flag cleared", flag.get())
        }
    }

    fun testActionPerformedWithNoGeneratorDoesNothing() {
        startServer()
        val marker = File(base, "ran-none")
        bender.install("touch '${marker.path}'\nexit 1\n")
        fusesoc.install("touch '${marker.path}'\nexit 1\n")
        RtlumeSettings.getInstance().benderPath = bender.path
        RtlumeSettings.getInstance().fusesocPath = fusesoc.path
        val settings = RtlumeProjectSettings.getInstance(project)
        val buildFileBefore = settings.buildFile
        val flag = RtlumeGenerateBuildFileState.getInstance(project).running
        val wasTrusted = TrustedProjects.isProjectTrusted(project)
        try {
            for (trusted in listOf(true, false)) {
                TrustedProjects.setProjectTrusted(project, trusted)
                assertEquals(trusted, TrustedProjects.isProjectTrusted(project))
                settings.filelistGenerator = RtlumeFilelistGenerator.NONE
                val action = RtlumeGenerateBuildFileAction()
                val notifications = collectNotifications { action.actionPerformed(TestActionEvent.createTestEvent(action)) }
                assertTrue("trusted=$trusted: $notifications", notifications.isEmpty())
                assertFalse("trusted=$trusted: the fake tool must not run", marker.exists())
                assertFalse("trusted=$trusted: flag must stay false", flag.get())
                assertEquals(buildFileBefore, settings.buildFile)
            }
        } finally {
            TrustedProjects.setProjectTrusted(project, wasTrusted)
        }
    }

    fun testTaskTitleNamesTheTool() {
        startServer()
        assertEquals("Generating build file with FuseSoC", task(RtlumeFilelistGenerator.FUSESOC, fusesoc.path).title)
        assertEquals("Generating build file with Bender", task(RtlumeFilelistGenerator.BENDER, bender.path).title)
    }

    fun testCancelledEndsSilentlyAndLeavesEverythingAlone() {
        startServer()
        val settings = RtlumeProjectSettings.getInstance(project)
        val buildFileBefore = settings.buildFile
        val sourceBefore = settings.compilationSource
        for (tool in listOf(RtlumeFilelistGenerator.BENDER, RtlumeFilelistGenerator.FUSESOC)) {
            val started = File(base, "started-$tool")
            val fake = if (tool == RtlumeFilelistGenerator.BENDER) bender else fusesoc
            fake.install("touch '${started.path}'\nexec sleep 30\n")
            val flag = RtlumeGenerateBuildFileState.getInstance(project).running
            flag.set(true)
            val t = task(tool, fake.path)
            val indicator = EmptyProgressIndicator()
            // The runner reads ProgressManager.progressIndicator, so run under runProcess and cancel from another thread.
            val canceller = Thread {
                val deadline = System.nanoTime() + 20_000_000_000L
                while (!started.exists() && System.nanoTime() < deadline) Thread.sleep(20)
                indicator.cancel()
            }
            val notifications = collectNotifications {
                canceller.start()
                try {
                    com.intellij.openapi.progress.ProgressManager.getInstance().runProcess({ t.run(indicator) }, indicator)
                    t.onSuccess()
                } finally {
                    // The platform calls onCancel() and onFinished() on cancellation (CoreProgressManager.finishTask).
                    t.onCancel()
                    t.onFinished()
                    canceller.join(30_000)
                }
            }
            assertTrue("$tool: fake tool must have started", started.exists())
            val r = t.result
            assertTrue("$tool: $r", r is GenerateResult.Ended && r.outcome is RtlumeGenerationOutcome.Cancelled)
            assertTrue("$tool: $notifications", notifications.isEmpty())
            assertEquals(buildFileBefore, settings.buildFile)
            assertEquals(sourceBefore, settings.compilationSource)
            assertFalse("$tool: flag cleared", flag.get())
            assertFalse(built(if (tool == RtlumeFilelistGenerator.BENDER) "rtlume-bender.f" else "rtlume-fusesoc.f").exists())
        }
        assertEquals(0, setBuildFileCount())
    }

    fun testActionIsRegisteredInPluginXml() {
        val action = ActionManager.getInstance().getAction("dev.rtlume.project.generator.GenerateBuildFile")
        assertTrue(action.toString(), action is RtlumeGenerateBuildFileAction)
    }
}
