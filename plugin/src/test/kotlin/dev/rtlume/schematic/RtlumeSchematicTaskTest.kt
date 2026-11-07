package dev.rtlume.schematic

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.Task
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeSharedFakeExecutable
import dev.rtlume.lsp.RtlumeLspNotifications
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.run.filelist.Filelist
import dev.rtlume.run.verilator.sanitizeDirSegment
import dev.rtlume.schematic.view.DotLayout
import dev.rtlume.schematic.view.RtlumeDiagram
import dev.rtlume.schematic.view.RtlumeDiagramEditorProvider
import dev.rtlume.schematic.view.RtlumeDiagramFile
import dev.rtlume.settings.RtlumeSettings
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException

/**
 * [showDiagram] and [SchematicTask] with a canned pipeline (PLAN.md M23 E2a). Tabs open in `TestEditorManagerImpl`,
 * which only selects our editor through [FileEditorProvider.KEY] (see `RtlumeDiagramEditorTest`), so the tests pass
 * that in through the task's `prepareFile` hook.
 */
class RtlumeSchematicTaskTest : RtlumePlatformTestCase() {

    private val fakeYosys = RtlumeSharedFakeExecutable.named("fake-yosys-schematic-task")
    private val fakeDot = RtlumeSharedFakeExecutable.named("fake-dot-schematic-task")
    private lateinit var work: Path
    private lateinit var buildFile: Path
    private var savedYosys = ""
    private var savedDot = ""
    private var savedSource = RtlumeCompilationSource.NONE
    private var savedBuildFile = ""
    private var wasTrusted = true

    override fun setUp() {
        super.setUp()
        val app = RtlumeSettings.getInstance()
        val settings = RtlumeProjectSettings.getInstance(project)
        savedYosys = app.yosysPath
        savedDot = app.dotPath
        savedSource = settings.compilationSource
        savedBuildFile = settings.buildFile
        wasTrusted = TrustedProjects.isProjectTrusted(project)
        work = Files.createTempDirectory("rtlume-schematic-task-test").toRealPath()
        Files.writeString(work.resolve("a.sv"), "module top; endmodule\n")
        buildFile = work.resolve("build.f")
        Files.writeString(buildFile, "a.sv\n")
        app.yosysPath = fakeYosys.path.toString()
        app.dotPath = fakeDot.path.toString()
        useBuildFile()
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
            val manager = FileEditorManager.getInstance(project)
            for (f in manager.openFiles.filterIsInstance<RtlumeDiagramFile>()) manager.closeFile(f)
        }
        step { TrustedProjects.setProjectTrusted(project, wasTrusted) }
        step { RtlumeSchematicState.getInstance(project).running.set(false) }
        step {
            val settings = RtlumeProjectSettings.getInstance(project)
            settings.compilationSource = savedSource
            settings.buildFile = savedBuildFile
        }
        step {
            RtlumeSettings.getInstance().yosysPath = savedYosys
            RtlumeSettings.getInstance().dotPath = savedDot
        }
        step { fakeYosys.install("exit 3\n") }
        step { fakeDot.install("exit 3\n") }
        if (::work.isInitialized) step { check(work.toFile().deleteRecursively() && !Files.exists(work)) { "couldn't delete $work" } }
        try {
            super.tearDown()
        } catch (t: Throwable) {
            failure?.addSuppressed(t) ?: run { failure = t }
        }
        failure?.let { throw it }
    }

    private fun useBuildFile(path: String = buildFile.toString()) {
        val settings = RtlumeProjectSettings.getInstance(project)
        settings.compilationSource = RtlumeCompilationSource.BUILD_FILE
        settings.buildFile = path
    }

    private fun diagram(title: String = "top schematic", notes: List<String> = emptyList()) =
        RtlumeDiagram(title, "<svg/>", DotLayout(emptyList(), 10.0, 10.0), emptyMap(), notes, work, DotPalette.LIGHT)

    private fun ok(vararg d: RtlumeDiagram): SchematicRunResult = SchematicRunResult.Ok(d.toList())

    private val noPipeline: (Filelist, Path, String, String, Path) -> SchematicRunResult =
        { _, _, _, _, _ -> throw AssertionError("the pipeline must not run") }

    private fun task(
        mode: SchematicMode = SchematicMode.SCHEMATIC,
        top: String = "top",
        pipeline: (Filelist, Path, String, String, Path) -> SchematicRunResult,
    ) = SchematicTask(project, top, mode, buildFile, DotPalette.LIGHT, pipeline) {
        it.putUserData(FileEditorProvider.KEY, RtlumeDiagramEditorProvider())
    }

    /** A task with the default pipeline: [SchematicRunner.run] on the shared fake executables. */
    private fun realPipelineTask(mode: SchematicMode) =
        SchematicTask(project, "top", mode, buildFile, DotPalette.LIGHT, prepareFile = {
            it.putUserData(FileEditorProvider.KEY, RtlumeDiagramEditorProvider())
        })

    private fun runTask(t: SchematicTask) {
        // As showDiagram leaves it: the flag is set while the task runs.
        RtlumeSchematicState.getInstance(project).running.set(true)
        try {
            t.run(EmptyProgressIndicator())
            t.onSuccess()
        } finally {
            t.onFinished()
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

    private fun diagramFiles() = FileEditorManager.getInstance(project).openFiles.filterIsInstance<RtlumeDiagramFile>()

    private fun single(list: List<Notification>): Notification {
        assertEquals(list.toString(), 1, list.size)
        return list[0]
    }

    private fun assertNeedsBuildFile(n: Notification) {
        assertEquals(NotificationType.WARNING, n.type)
        assertTrue(n.content, n.content.contains("change the source to build file"))
        assertEquals(listOf("Open project settings"), n.actions.map { it.templateText })
    }

    private fun showWithoutTask(): Pair<List<Notification>, Int> {
        var started = 0
        val notes = collectNotifications { showDiagram(project, "top", SchematicMode.SCHEMATIC) { started++ } }
        return notes to started
    }

    fun testRunTaskOpensTab() {
        val notes = collectNotifications { runTask(task { _, _, _, _, _ -> ok(diagram(notes = listOf("n1"))) }) }
        assertTrue(notes.toString(), notes.isEmpty())
        val files = diagramFiles()
        assertEquals(1, files.size)
        assertEquals("top schematic", files[0].name)
        assertEquals(listOf("n1"), files[0].diagram.notes)
        assertFalse(RtlumeSchematicState.getInstance(project).running.get())
    }

    fun testSeveralDiagramsOpenSeveralTabs() {
        runTask(task(SchematicMode.FSM) { _, _, _, _, _ -> ok(diagram("top a FSM"), diagram("top b FSM")) })
        assertEquals(setOf("top a FSM", "top b FSM"), diagramFiles().map { it.name }.toSet())
    }

    fun testSameTitleReusesTheTabAndUpdatesIt() {
        runTask(task { _, _, _, _, _ -> ok(diagram(notes = listOf("old"))) })
        val first = diagramFiles().single()
        assertEquals(listOf<Any>(first), FileEditorManager.getInstance(project).selectedFiles.toList())
        runTask(task { _, _, _, _, _ -> ok(diagram(notes = listOf("new"))) })
        val files = diagramFiles()
        assertEquals(1, files.size)
        assertSame(first, files[0])
        assertEquals(listOf("new"), files[0].diagram.notes)
        assertEquals(listOf<Any>(first), FileEditorManager.getInstance(project).selectedFiles.toList())
        runTask(task { _, _, _, _, _ -> ok(diagram("other title")) })
        assertEquals(2, diagramFiles().size)
        val other = diagramFiles().single { it.name == "other title" }
        assertEquals(listOf<Any>(other), FileEditorManager.getInstance(project).selectedFiles.toList())
        // Reusing the first tab selects it again.
        runTask(task { _, _, _, _, _ -> ok(diagram(notes = listOf("again"))) })
        assertEquals(listOf<Any>(first), FileEditorManager.getInstance(project).selectedFiles.toList())
    }

    fun testUntrustedProjectShowsNotificationAndDoesNotStart() {
        TrustedProjects.setProjectTrusted(project, false)
        assertFalse(TrustedProjects.isProjectTrusted(project))
        val (notes, started) = showWithoutTask()
        assertEquals(0, started)
        val n = single(notes)
        assertEquals(NotificationType.WARNING, n.type)
        assertTrue(n.content, n.content.contains("trusted"))
        assertFalse(RtlumeSchematicState.getInstance(project).running.get())
    }

    fun testOtherSourcesAndBlankBuildFileDoNotStartATask() {
        val settings = RtlumeProjectSettings.getInstance(project)
        val cases = listOf(
            RtlumeCompilationSource.TOP_FILE to buildFile.toString(),
            RtlumeCompilationSource.NONE to buildFile.toString(),
            RtlumeCompilationSource.BUILD_FILE to "",
            RtlumeCompilationSource.BUILD_FILE to "   ",
            // Relative value and a project root without a nio path (light fixture): no root to resolve against.
            RtlumeCompilationSource.BUILD_FILE to "build.f",
        )
        for ((source, file) in cases) {
            settings.compilationSource = source
            settings.buildFile = file
            val (notes, started) = showWithoutTask()
            assertEquals("$source '$file'", 0, started)
            assertNeedsBuildFile(single(notes))
            assertFalse(RtlumeSchematicState.getInstance(project).running.get())
        }
    }

    fun testMissingUnparsableAndSourcelessBuildFileEndInTheSameNotification() {
        val contents = mutableListOf<String>()
        // Missing file.
        Files.delete(buildFile)
        collectNotifications { runTask(task(pipeline = noPipeline)) }.let { contents += single(it).also(::assertNeedsBuildFile).content }
        // Unparsable: an include that does not exist is a parser diagnostic.
        Files.writeString(buildFile, "-f nosuch.f\n")
        collectNotifications { runTask(task(pipeline = noPipeline)) }.let { contents += single(it).also(::assertNeedsBuildFile).content }
        // No source files.
        Files.writeString(buildFile, "// nothing\n")
        collectNotifications { runTask(task(pipeline = noPipeline)) }.let { contents += single(it).also(::assertNeedsBuildFile).content }
        assertEquals(contents.toString(), 1, contents.toSet().size)
        assertEquals(0, diagramFiles().size)
    }

    fun testYosysNotFound() {
        RtlumeSettings.getInstance().yosysPath = work.resolve("no-such-yosys").toString()
        val n = single(collectNotifications { runTask(task(pipeline = noPipeline)) })
        assertEquals(NotificationType.WARNING, n.type)
        assertTrue(n.content, n.content.startsWith("yosys not found at"))
        assertEquals(listOf("Configure…"), n.actions.map { it.templateText })
    }

    fun testDotNotFound() {
        RtlumeSettings.getInstance().dotPath = work.resolve("no-such-dot").toString()
        val n = single(collectNotifications { runTask(task(pipeline = noPipeline)) })
        assertTrue(n.content, n.content.startsWith("Graphviz dot not found at"))
        assertEquals(listOf("Configure…"), n.actions.map { it.templateText })
    }

    fun testPipelineGetsTheResolvedInputs() {
        var seen: List<Any>? = null
        runTask(
            task { filelist, workDir, yosys, dot, json ->
                seen = listOf(filelist.files, workDir, yosys, dot, json)
                ok(diagram())
            },
        )
        val s = seen!!
        assertEquals(1, (s[0] as List<*>).size)
        assertEquals(work, s[1])
        assertEquals(fakeYosys.path.toString(), s[2])
        assertEquals(fakeDot.path.toString(), s[3])
        val expectedDir = PathManager.getSystemDir().resolve("rtlume").resolve("schematic")
            .resolve(sanitizeDirSegment(project.locationHash))
        val json = s[4] as Path
        assertEquals(expectedDir, json.parent)
        assertTrue(json.toString(), json.fileName.toString().endsWith(".json"))
        assertFalse("the seam creates nothing on disk", Files.exists(json))
    }

    fun testJsonPathsAreUniqueAndSanitized() {
        val dir = Path.of("/sys")
        val a = schematicJsonPath(dir, "my proj:1;2")
        val b = schematicJsonPath(dir, "my proj:1;2")
        assertEquals(Path.of("/sys/rtlume/schematic/my_proj_1_2"), a.parent)
        assertFalse(a == b)
    }

    fun testFailedNotificationEscapesAndTruncates() {
        val boundary = "x".repeat(499) + "<tail"
        val over = "y".repeat(500) + "<hidden"
        val amps = "&".repeat(600)
        val tail = listOf("stderr a<b & c", boundary, over, amps)
        val n = single(
            collectNotifications {
                runTask(task { _, _, _, _, _ -> SchematicRunResult.Failed("bad <top> & \"more\"", tail) })
            },
        )
        assertEquals(NotificationType.WARNING, n.type)
        assertEquals(listOf("Configure…"), n.actions.map { it.templateText })
        assertTrue(n.content, n.content.startsWith("Diagram failed: bad &lt;top&gt; &amp;"))
        assertTrue(n.content.contains("stderr a&lt;b &amp; c"))
        assertFalse("raw angle bracket from stderr", n.content.contains("a<b"))
        // A '<' at position 499 survives, escaped whole; one at position 500 is cut away.
        assertTrue(n.content.contains("x".repeat(499) + "&lt;"))
        assertFalse(n.content.contains("hidden"))
        assertFalse(n.content.contains("tail"))
        // Every '&' starts a complete entity: the cut never lands inside one.
        val broken = Regex("&(?!(amp|lt|gt|quot|apos|#\\d+);)").find(n.content)
        assertNull("broken entity at ${broken?.range}", broken)
        val lines = n.content.split("<br>")
        assertEquals(lines.toString().take(200), 5, lines.size)
        assertTrue("an ellipsis marks a cut line", (2..4).all { lines[it].endsWith("…") })
        assertFalse(lines[0].endsWith("…") || lines[1].endsWith("…"))
        assertEquals(500, lines[4].removeSuffix("…").split("&amp;").size - 1)
        assertFalse(diagramFiles().isNotEmpty())
    }

    fun testTooLarge() {
        val n = single(collectNotifications { runTask(task { _, _, _, _, _ -> SchematicRunResult.TooLarge(1234) }) })
        assertEquals(NotificationType.WARNING, n.type)
        assertTrue(n.content, n.content.contains("1234") && n.content.contains("top"))
        assertEquals(0, diagramFiles().size)
    }

    fun testNoFsmIsInformationAndNamesTheThreeMisses() {
        val n = single(
            collectNotifications { runTask(task(SchematicMode.FSM) { _, _, _, _, _ -> SchematicRunResult.NoFsm }) },
        )
        assertEquals(NotificationType.INFORMATION, n.type)
        for (phrase in listOf("connected to a port", "self-resetting", "synchronous reset")) {
            assertTrue("$phrase: ${n.content}", n.content.contains(phrase))
        }
        assertEquals(0, diagramFiles().size)
    }

    fun testCancelIsSilentAndLeavesTabsAlone() {
        runTask(task { _, _, _, _, _ -> ok(diagram(notes = listOf("kept"))) })
        val notes = collectNotifications {
            val t = task { _, _, _, _, _ -> throw ProcessCanceledException() }
            RtlumeSchematicState.getInstance(project).running.set(true)
            try {
                t.run(EmptyProgressIndicator())
                fail("run must rethrow the cancel")
            } catch (e: ProcessCanceledException) {
                t.onCancel()
            } finally {
                t.onFinished()
            }
            assertNull(t.result)
        }
        assertTrue(notes.toString(), notes.isEmpty())
        assertEquals(listOf("kept"), diagramFiles().single().diagram.notes)
        assertFalse(RtlumeSchematicState.getInstance(project).running.get())
    }

    fun testNonPceCancellationBecomesProcessCanceled() {
        val cause = CancellationException("coroutine cancel")
        val t = task { _, _, _, _, _ -> throw cause }
        try {
            t.run(EmptyProgressIndicator())
            fail("run must throw")
        } catch (e: ProcessCanceledException) {
            assertSame(cause, e.cause)
        }
        assertNull(t.result)
    }

    fun testUnexpectedExceptionBecomesFailureNotification() {
        val n = single(
            collectNotifications {
                runTask(task { _, _, _, _, _ -> throw IllegalStateException("boom <x>") })
            },
        )
        assertEquals(NotificationType.WARNING, n.type)
        assertTrue(n.content, n.content.contains("unexpected error: boom &lt;x&gt;"))
        assertFalse(RtlumeSchematicState.getInstance(project).running.get())
    }

    fun testBusyFlagMakesTheSecondCallSilent() {
        val state = RtlumeSchematicState.getInstance(project)
        assertTrue(state.running.compareAndSet(false, true))
        val (notes, started) = showWithoutTask()
        assertEquals(0, started)
        assertTrue(notes.toString(), notes.isEmpty())
        assertTrue("another run's flag must stay set", state.running.get())
    }

    fun testShowDiagramSetsTheFlagAndStartsOneTask() {
        var started: Task.Backgroundable? = null
        showDiagram(project, "top", SchematicMode.SCHEMATIC) { started = it }
        assertTrue(started is SchematicTask)
        assertTrue(RtlumeSchematicState.getInstance(project).running.get())
        started!!.onFinished()
        assertFalse(RtlumeSchematicState.getInstance(project).running.get())
    }

    fun testOnFinishedClearsTheFlag() {
        val state = RtlumeSchematicState.getInstance(project)
        state.running.set(true)
        task { _, _, _, _, _ -> ok(diagram()) }.onFinished()
        assertFalse(state.running.get())
    }

    fun testStartThrowingClearsTheFlagThroughShowDiagram() {
        try {
            showDiagram(project, "top", SchematicMode.SCHEMATIC) { throw IllegalStateException("cannot start") }
            fail("showDiagram must rethrow")
        } catch (e: IllegalStateException) {
            assertEquals("cannot start", e.message)
        }
        assertFalse(RtlumeSchematicState.getInstance(project).running.get())
    }

    fun testRealProgressManagerRunClearsTheFlag() {
        // No injected pipeline: yosys cannot be resolved, so the task ends in the not-found notification.
        RtlumeSettings.getInstance().yosysPath = work.resolve("no-such-yosys").toString()
        val notes = collectNotifications {
            showDiagram(project, "top", SchematicMode.SCHEMATIC)
            PlatformTestUtil.waitWithEventsDispatching(
                "the flag was never cleared",
                { !RtlumeSchematicState.getInstance(project).running.get() },
                20,
            )
        }
        assertTrue(notes.toString(), single(notes).content.startsWith("yosys not found"))
    }

    fun testResolveSchematicBuildFileTable() {
        val bf = RtlumeCompilationSource.BUILD_FILE
        val absolute = buildFile.toString()
        val neverCalled: () -> Path? = { throw AssertionError("an absolute value must not ask for the root") }
        // Relative value and a real root: absolute and normalized.
        assertEquals(buildFile, resolveSchematicBuildFile({ work }, bf, "sub/../build.f"))
        // Absolute value: the root lambda is not called.
        assertEquals(buildFile, resolveSchematicBuildFile(neverCalled, bf, absolute))
        // Relative value, no root.
        assertNull(resolveSchematicBuildFile({ null }, bf, "build.f"))
        assertNull(resolveSchematicBuildFile({ throw UnsupportedOperationException() }, bf, "build.f"))
        // Blank value, even with a real root.
        assertNull(resolveSchematicBuildFile({ work }, bf, "  "))
        assertNull(resolveSchematicBuildFile({ work }, bf, ""))
        // NUL is an invalid path, relative or absolute.
        assertNull(resolveSchematicBuildFile({ work }, bf, "a\u0000b"))
        assertNull(resolveSchematicBuildFile(neverCalled, bf, "/a\u0000b"))
        // Other sources.
        assertNull(resolveSchematicBuildFile({ work }, RtlumeCompilationSource.TOP_FILE, absolute))
        assertNull(resolveSchematicBuildFile({ work }, RtlumeCompilationSource.NONE, absolute))
    }

    fun testDefaultPipelineRunsYosysInBothModes() {
        for (mode in SchematicMode.values()) {
            val log = work.resolve("yosys-${mode.name}.log")
            fakeYosys.install(
                "{ echo \"\$0\"; pwd -P; for a in \"\$@\"; do echo \"\$a\"; done; } > '$log'\nexit 1\n",
            )
            val t = realPipelineTask(mode)
            val n = single(collectNotifications { runTask(t) })
            assertEquals(NotificationType.WARNING, n.type)
            assertTrue("$mode: ${n.content}", n.content.contains("yosys exited with code 1"))
            val lines = Files.readAllLines(log)
            assertEquals("$mode: the executed file is yosys, not dot", fakeYosys.path, lines[0])
            assertEquals("$mode: cwd is the .f directory", work.toString(), lines[1])
            val argv = lines.drop(2)
            assertTrue("$mode: $argv", argv.any { it == "hierarchy -top top" })
            assertEquals("$mode: $argv", mode == SchematicMode.FSM, argv.any { it.contains("fsm_extract") })
            assertEquals(0, diagramFiles().size)
            assertFalse(RtlumeSchematicState.getInstance(project).running.get())
        }
        assertEquals("Generating schematic", realPipelineTask(SchematicMode.SCHEMATIC).title)
        assertEquals("Extracting state machines", realPipelineTask(SchematicMode.FSM).title)
    }

    fun testUntrustedWinsOverBuildFileNotification() {
        // Not a build file setup, and untrusted: only the trust notification.
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        TrustedProjects.setProjectTrusted(project, false)
        val (notes, started) = showWithoutTask()
        assertEquals(0, started)
        val n = single(notes)
        assertTrue(n.content, n.content.contains("trusted"))
        assertFalse(n.content, n.content.contains("build file"))
    }

    fun testExceptionWithoutMessageNamesTheClass() {
        val n = single(collectNotifications { runTask(task { _, _, _, _, _ -> throw RuntimeException() }) })
        assertTrue(n.content, n.content.contains("unexpected error: RuntimeException"))
        assertFalse(n.content, n.content.contains("null"))
        assertFalse(RtlumeSchematicState.getInstance(project).running.get())
    }

    fun testTopIsEscapedInTooLargeAndNoFsm() {
        val large = single(
            collectNotifications {
                runTask(task(top = "<b>") { _, _, _, _, _ -> SchematicRunResult.TooLarge(7) })
            },
        )
        assertTrue(large.content, large.content.contains("&lt;b&gt;"))
        assertFalse(large.content, large.content.contains("<b>"))
        val noFsm = single(
            collectNotifications {
                runTask(task(SchematicMode.FSM, "<b>") { _, _, _, _, _ -> SchematicRunResult.NoFsm })
            },
        )
        assertTrue(noFsm.content, noFsm.content.contains("&lt;b&gt;"))
        assertFalse(noFsm.content, noFsm.content.contains("<b>"))
    }

    fun testEscapeNotificationLines() {
        val escape = RtlumeLspNotifications::escapeNotificationLines
        val max = RtlumeLspNotifications.MAX_NOTIFICATION_LINE
        assertEquals(500, max)
        assertEquals("x".repeat(500), escape("x".repeat(500)))
        assertEquals("x".repeat(500) + "…", escape("x".repeat(501)))
        // A high surrogate at index 499: step back one, no lone surrogate is left.
        val pair = "😀"
        val cut = escape("x".repeat(499) + pair + "tail")
        assertEquals("x".repeat(499) + "…", cut)
        assertTrue(cut.none { Character.isSurrogate(it) })
        // A whole pair that ends exactly at 500 stays.
        assertEquals("x".repeat(498) + pair + "…", escape("x".repeat(498) + pair + "tail"))
        // One element with a newline.
        assertEquals("a&lt;<br>b", escape("a<\nb"))
    }
}
