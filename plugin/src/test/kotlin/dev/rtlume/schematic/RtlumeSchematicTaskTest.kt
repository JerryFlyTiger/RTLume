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
import java.util.concurrent.CopyOnWriteArrayList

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

    private fun diagram(
        title: String = "top schematic",
        notes: List<String> = emptyList(),
        palette: DotPalette = DotPalette.LIGHT,
    ) = RtlumeDiagram(title, "<svg/>", DotLayout(emptyList(), 10.0, 10.0), emptyMap(), notes, work, palette)

    private fun ok(vararg d: RtlumeDiagram): SchematicRunResult = SchematicRunResult.Ok(d.toList())

    private val noPipeline: (Filelist, Path, String, String, Path) -> SchematicRunResult =
        { _, _, _, _, _ -> throw AssertionError("the pipeline must not run") }

    /** Regeneration seams: the palette the IDE "wants", the pipeline of a regeneration, and the tasks it started. */
    private var wantedPalette = DotPalette.LIGHT
    private var regenPipeline: (Filelist, Path, String, String, Path) -> SchematicRunResult = noPipeline
    private val regenStarted = mutableListOf<Task.Backgroundable>()

    /** The palette each regeneration's pipeline was asked for. */
    private val pipelinePalettes = mutableListOf<DotPalette>()

    private fun regenSeams(top: String, mode: SchematicMode) =
        DiagramRegen(
            top, mode, { wantedPalette },
            { p -> pipelinePalettes += p; { f, w, y, d, j -> regenPipeline(f, w, y, d, j) } },
            { regenStarted += it },
        )

    private fun task(
        mode: SchematicMode = SchematicMode.SCHEMATIC,
        top: String = "top",
        pipeline: (Filelist, Path, String, String, Path) -> SchematicRunResult,
    ) = SchematicTask(
        project, top, mode, buildFile, DotPalette.LIGHT, pipeline,
        { it.putUserData(FileEditorProvider.KEY, RtlumeDiagramEditorProvider()) },
        regenSeams(top, mode),
    )

    /** A task with the default pipeline: [SchematicRunner.run] on the shared fake executables. */
    private fun realPipelineTask(mode: SchematicMode) =
        SchematicTask(project, "top", mode, buildFile, DotPalette.LIGHT, prepareFile = {
            it.putUserData(FileEditorProvider.KEY, RtlumeDiagramEditorProvider())
        })

    /** Runs a regeneration task the way the progress framework does, without touching the flag. */
    private fun runRegen(t: Task.Backgroundable) {
        try {
            t.run(EmptyProgressIndicator())
            t.onSuccess()
        } catch (e: ProcessCanceledException) {
            t.onCancel()
        } finally {
            t.onFinished()
        }
    }

    /** Opens "top schematic" (LIGHT) and returns its file; regeneration seams are armed. */
    private fun openTab(title: String = "top schematic", mode: SchematicMode = SchematicMode.SCHEMATIC): RtlumeDiagramFile {
        runTask(task(mode) { _, _, _, _, _ -> ok(diagram(title, notes = listOf("old"))) })
        assertTrue(regenStarted.toString(), regenStarted.isEmpty())
        return diagramFiles().single { it.name == title }
    }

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

    private fun collectNotifications(
        notifications: MutableList<Notification> = CopyOnWriteArrayList(),
        block: () -> Unit,
    ): List<Notification> {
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

    // ---- M23 E2b: theme regeneration ----

    fun testThemeChangeRegeneratesAndUpdatesTheTab() {
        val file = openTab()
        var seen: List<Any>? = null
        regenPipeline = { filelist, workDir, yosys, dot, _ ->
            seen = listOf(filelist.files.size, workDir, yosys, dot)
            ok(diagram(notes = listOf("new"), palette = DotPalette.DARK))
        }
        wantedPalette = DotPalette.DARK
        val notes = collectNotifications {
            file.paletteChanged(DotPalette.DARK)
            assertEquals(1, regenStarted.size)
            assertEquals("the pipeline is built for the wanted palette", listOf(DotPalette.DARK), pipelinePalettes)
            assertTrue(regenStarted[0] is ThemeRegenTask)
            runRegen(regenStarted[0])
        }
        assertTrue(notes.toString(), notes.isEmpty())
        assertEquals(listOf("new"), file.diagram.notes)
        assertEquals(DotPalette.DARK, file.diagram.palette)
        // The settings and the filelist were read again, like the manual path does.
        assertEquals(listOf(1, work, fakeYosys.path.toString(), fakeDot.path.toString()), seen)
        assertEquals(1, diagramFiles().size)
    }

    fun testRegenDoesNotClearTheFlagOfAManualRun() {
        val file = openTab()
        regenPipeline = { _, _, _, _, _ -> ok(diagram(palette = DotPalette.DARK)) }
        wantedPalette = DotPalette.DARK
        file.paletteChanged(DotPalette.DARK)
        val state = RtlumeSchematicState.getInstance(project)
        // A manual run is in progress: its flag is set while the regeneration ends.
        state.running.set(true)
        runRegen(regenStarted.single())
        assertTrue("the regeneration must not clear the manual run's flag", state.running.get())
        assertEquals(DotPalette.DARK, file.diagram.palette)
        // The regeneration does not wait for the flag either: a theme change while the flag is set (the manual
        // run is still going) starts one all the same.
        wantedPalette = DotPalette.LIGHT
        file.paletteChanged(DotPalette.LIGHT)
        assertEquals(2, regenStarted.size)
        assertTrue(state.running.get())
        // The manual task still clears the flag.
        task { _, _, _, _, _ -> ok(diagram()) }.onFinished()
        assertFalse(state.running.get())
    }

    fun testRegenFailureKeepsTheOldDiagramNotifiesAndRetriesOnTheNextThemeChange() {
        val file = openTab()
        regenPipeline = { _, _, _, _, _ -> SchematicRunResult.Failed("regen <broke>", listOf("err line")) }
        wantedPalette = DotPalette.DARK
        val notes = collectNotifications {
            file.paletteChanged(DotPalette.DARK)
            runRegen(regenStarted.single())
        }
        val n = single(notes)
        assertTrue(n.content, n.content.startsWith("Diagram failed: regen &lt;broke&gt;"))
        assertTrue(n.content, n.content.contains("err line"))
        assertEquals(listOf("old"), file.diagram.notes)
        assertEquals(DotPalette.LIGHT, file.diagram.palette)
        // The same palette again is deduplicated by paletteChanged: no second try.
        file.paletteChanged(DotPalette.DARK)
        assertEquals(1, regenStarted.size)
        // Back to LIGHT: the tab still shows LIGHT, so nothing starts.
        wantedPalette = DotPalette.LIGHT
        file.paletteChanged(DotPalette.LIGHT)
        assertEquals(1, regenStarted.size)
        // The next real change to DARK tries again.
        wantedPalette = DotPalette.DARK
        regenPipeline = { _, _, _, _, _ -> ok(diagram(notes = listOf("recovered"), palette = DotPalette.DARK)) }
        file.paletteChanged(DotPalette.DARK)
        assertEquals(2, regenStarted.size)
        runRegen(regenStarted[1])
        assertEquals(listOf("recovered"), file.diagram.notes)
    }

    fun testRegenCancelIsSilentAndKeepsTheOldDiagram() {
        val file = openTab()
        regenPipeline = { _, _, _, _, _ -> throw ProcessCanceledException() }
        wantedPalette = DotPalette.DARK
        val notes = collectNotifications {
            file.paletteChanged(DotPalette.DARK)
            val t = regenStarted.single()
            try {
                t.run(EmptyProgressIndicator())
                fail("run must rethrow the cancel")
            } catch (e: ProcessCanceledException) {
                t.onCancel()
            }
            assertNull((t as ThemeRegenTask).result)
        }
        assertTrue(notes.toString(), notes.isEmpty())
        assertEquals(listOf("old"), file.diagram.notes)
    }

    fun testRegenNonPceCancellationBecomesProcessCanceledAndIsSilent() {
        val file = openTab()
        val cause = CancellationException("coroutine cancel")
        regenPipeline = { _, _, _, _, _ -> throw cause }
        wantedPalette = DotPalette.DARK
        val notes = collectNotifications {
            file.paletteChanged(DotPalette.DARK)
            try {
                regenStarted.single().run(EmptyProgressIndicator())
                fail("run must throw")
            } catch (e: ProcessCanceledException) {
                assertSame(cause, e.cause)
            }
        }
        assertTrue(notes.toString(), notes.isEmpty())
        assertEquals(listOf("old"), file.diagram.notes)
    }

    fun testRegenUnexpectedExceptionBecomesFailureNotification() {
        val file = openTab()
        regenPipeline = { _, _, _, _, _ -> throw IllegalStateException("boom <x>") }
        wantedPalette = DotPalette.DARK
        val n = single(
            collectNotifications {
                file.paletteChanged(DotPalette.DARK)
                runRegen(regenStarted.single())
            },
        )
        assertTrue(n.content, n.content.contains("unexpected error: boom &lt;x&gt;"))
        assertEquals(listOf("old"), file.diagram.notes)
    }

    fun testRegenWithoutThisFilesTitleKeepsTheOldDiagramAndNotifies() {
        val file = openTab("top a FSM", SchematicMode.FSM)
        wantedPalette = DotPalette.DARK
        // One machine fewer: the result has "top b FSM" only.
        regenPipeline = { _, _, _, _, _ -> ok(diagram("top b FSM", palette = DotPalette.DARK)) }
        file.paletteChanged(DotPalette.DARK)
        val missing = single(collectNotifications { runRegen(regenStarted[0]) })
        assertTrue(missing.content, missing.content.contains("top a FSM"))
        assertEquals(listOf("old"), file.diagram.notes)
        assertEquals(1, diagramFiles().size)
        // NoFsm counts the same way.
        wantedPalette = DotPalette.LIGHT
        file.paletteChanged(DotPalette.LIGHT)
        assertEquals(1, regenStarted.size)
        wantedPalette = DotPalette.DARK
        regenPipeline = { _, _, _, _, _ -> SchematicRunResult.NoFsm }
        file.paletteChanged(DotPalette.DARK)
        val noFsm = single(collectNotifications { runRegen(regenStarted[1]) })
        assertTrue(noFsm.content, noFsm.content.contains("top a FSM"))
        assertEquals(listOf("old"), file.diagram.notes)
    }

    fun testRegenAfterTheSettingsChangedFailsWithoutStartingATask() {
        val file = openTab()
        wantedPalette = DotPalette.DARK
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        val needs = single(collectNotifications { file.paletteChanged(DotPalette.DARK) })
        assertNeedsBuildFile(needs)
        assertTrue(regenStarted.isEmpty())
        assertEquals(listOf("old"), file.diagram.notes)
        // Back to the palette the tab shows, with the build file still unusable: nothing happens, no notification.
        wantedPalette = DotPalette.LIGHT
        assertTrue(collectNotifications { file.paletteChanged(DotPalette.LIGHT) }.isEmpty())
        // Untrusted: the trust notification instead.
        useBuildFile()
        TrustedProjects.setProjectTrusted(project, false)
        wantedPalette = DotPalette.DARK
        val trust = single(collectNotifications { file.paletteChanged(DotPalette.DARK) })
        assertTrue(trust.content, trust.content.contains("trusted"))
        // And back to LIGHT while untrusted: the skip comes before the trust check, so no notification.
        wantedPalette = DotPalette.LIGHT
        assertTrue(collectNotifications { file.paletteChanged(DotPalette.LIGHT) }.isEmpty())
        assertTrue(regenStarted.isEmpty())
    }

    fun testRegenAfterTheBuildFileVanishedKeepsTheOldDiagramAndNotifies() {
        val file = openTab()
        wantedPalette = DotPalette.DARK
        Files.delete(buildFile)
        file.paletteChanged(DotPalette.DARK)
        val n = single(collectNotifications { runRegen(regenStarted.single()) })
        assertNeedsBuildFile(n)
        assertEquals(listOf("old"), file.diagram.notes)
    }

    fun testOutOfOrderRegenResultsAreDropped() {
        val file = openTab()
        // Two regenerations are in flight. The second event's argument (LIGHT) disagrees with wantedPalette (DARK) on
        // purpose: that is only how two get started; both pipelines are asked for DARK (pipelinePalettes == [DARK, DARK]).
        wantedPalette = DotPalette.DARK
        file.paletteChanged(DotPalette.DARK)
        file.paletteChanged(DotPalette.LIGHT)
        assertEquals(2, regenStarted.size)
        // The newer one finishes first and is applied.
        regenPipeline = { _, _, _, _, _ -> ok(diagram(notes = listOf("newer"), palette = DotPalette.DARK)) }
        runRegen(regenStarted[1])
        assertEquals(listOf("newer"), file.diagram.notes)
        // The older one finishes last: dropped (it drew LIGHT here, not what the IDE wants), no notification.
        regenPipeline = { _, _, _, _, _ -> ok(diagram(notes = listOf("older"), palette = DotPalette.LIGHT)) }
        val notes = collectNotifications { runRegen(regenStarted[0]) }
        assertTrue(notes.toString(), notes.isEmpty())
        assertEquals(listOf("newer"), file.diagram.notes)
        assertEquals(DotPalette.DARK, file.diagram.palette)
    }

    fun testSupersededRegenWithTheWantedPaletteIsDroppedByGeneration() {
        val file = openTab()
        // The event arguments (DARK, LIGHT, DARK) disagree with wantedPalette (DARK throughout) on purpose: that is only
        // how three regenerations get in flight at once. All three pipelines are asked for DARK
        // (pipelinePalettes == [DARK, DARK, DARK]); the first and the second are stale by generation.
        wantedPalette = DotPalette.DARK
        file.paletteChanged(DotPalette.DARK)
        file.paletteChanged(DotPalette.LIGHT)
        file.paletteChanged(DotPalette.DARK)
        assertEquals(3, regenStarted.size)
        // The stale ones run first, while the tab's diagram is still the one they started from: only the
        // generation can drop them.
        regenPipeline = { _, _, _, _, _ -> ok(diagram(notes = listOf("older"), palette = DotPalette.DARK)) }
        runRegen(regenStarted[0])
        assertEquals("only the palette matches; the generation is stale", listOf("old"), file.diagram.notes)
        // A stale failure is silent too.
        regenPipeline = { _, _, _, _, _ -> SchematicRunResult.Failed("old failure", emptyList()) }
        val notes = collectNotifications { runRegen(regenStarted[1]) }
        assertTrue(notes.toString(), notes.isEmpty())
        // The newest one is applied.
        regenPipeline = { _, _, _, _, _ -> ok(diagram(notes = listOf("newest"), palette = DotPalette.DARK)) }
        runRegen(regenStarted[2])
        assertEquals(listOf("newest"), file.diagram.notes)
    }

    fun testRegenResultInAnotherPaletteThanWantedIsDropped() {
        val file = openTab()
        wantedPalette = DotPalette.DARK
        file.paletteChanged(DotPalette.DARK)
        // Latest generation, but the result was drawn in LIGHT while the IDE wants DARK.
        regenPipeline = { _, _, _, _, _ -> ok(diagram(notes = listOf("stale"), palette = DotPalette.LIGHT)) }
        runRegen(regenStarted.single())
        assertEquals(listOf("old"), file.diagram.notes)
    }

    fun testManualUpdateSupersedesARegenerationInFlight() {
        val file = openTab()
        wantedPalette = DotPalette.DARK
        file.paletteChanged(DotPalette.DARK)
        // The user shows the schematic again while the regeneration is still running.
        runTask(task { _, _, _, _, _ -> ok(diagram(notes = listOf("manual"), palette = DotPalette.DARK)) })
        assertEquals(listOf("manual"), file.diagram.notes)
        regenPipeline = { _, _, _, _, _ -> ok(diagram(notes = listOf("stale"), palette = DotPalette.DARK)) }
        val notes = collectNotifications { runRegen(regenStarted.single()) }
        assertTrue(notes.toString(), notes.isEmpty())
        assertEquals("the manual result must survive", listOf("manual"), file.diagram.notes)
    }

    fun testManualUpdateMakesALateRegenerationFailureSilent() {
        val file = openTab()
        wantedPalette = DotPalette.DARK
        file.paletteChanged(DotPalette.DARK)
        runTask(task { _, _, _, _, _ -> ok(diagram(notes = listOf("manual"), palette = DotPalette.DARK)) })
        regenPipeline = { _, _, _, _, _ -> SchematicRunResult.Failed("late failure", emptyList()) }
        val notes = collectNotifications { runRegen(regenStarted.single()) }
        assertTrue(notes.toString(), notes.isEmpty())
        assertEquals(listOf("manual"), file.diagram.notes)
    }

    fun testOpeningWithAnOutdatedPaletteRegeneratesRightAway() {
        // The theme switched to DARK while a LIGHT diagram was being generated.
        wantedPalette = DotPalette.DARK
        runTask(task { _, _, _, _, _ -> ok(diagram(notes = listOf("light"), palette = DotPalette.LIGHT)) })
        val file = diagramFiles().single()
        assertEquals(listOf("light"), file.diagram.notes)
        assertEquals(1, regenStarted.size)
        regenPipeline = { _, _, _, _, _ -> ok(diagram(notes = listOf("dark"), palette = DotPalette.DARK)) }
        runRegen(regenStarted[0])
        assertEquals(listOf("dark"), file.diagram.notes)
        // Same palette event afterwards: already recorded, nothing more starts.
        file.paletteChanged(DotPalette.DARK)
        assertEquals(1, regenStarted.size)
        // Reusing the open tab with an outdated diagram regenerates too.
        runTask(task { _, _, _, _, _ -> ok(diagram(notes = listOf("light again"), palette = DotPalette.LIGHT)) })
        assertEquals(2, regenStarted.size)
    }

    fun testRegenToolNotFoundNotifies() {
        val file = openTab()
        wantedPalette = DotPalette.DARK
        file.paletteChanged(DotPalette.DARK)
        RtlumeSettings.getInstance().dotPath = work.resolve("no-such-dot").toString()
        val n = single(collectNotifications { runRegen(regenStarted.single()) })
        assertTrue(n.content, n.content.startsWith("Graphviz dot not found at"))
        assertEquals(listOf("Configure…"), n.actions.map { it.templateText })
        assertEquals(listOf("old"), file.diagram.notes)
    }

    fun testRegenTooLargeNamesTheTopNotTheTabTitle() {
        runTask(task(top = "mytop") { _, _, _, _, _ -> ok(diagram(notes = listOf("old"))) })
        val file = diagramFiles().single()
        assertEquals("top schematic", file.name)
        regenPipeline = { _, _, _, _, _ -> SchematicRunResult.TooLarge(1234) }
        wantedPalette = DotPalette.DARK
        file.paletteChanged(DotPalette.DARK)
        val n = single(collectNotifications { runRegen(regenStarted.single()) })
        assertEquals(NotificationType.WARNING, n.type)
        assertTrue(n.content, n.content.startsWith("The schematic of mytop has 1234 cells"))
        assertFalse(n.content, n.content.contains("top schematic"))
        assertEquals(listOf("old"), file.diagram.notes)
    }

    fun testSeveralFsmTabsRegenerateIndependently() {
        runTask(
            task(SchematicMode.FSM) { _, _, _, _, _ ->
                ok(diagram("top a FSM", listOf("old a")), diagram("top b FSM", listOf("old b")))
            },
        )
        val a = diagramFiles().single { it.name == "top a FSM" }
        val b = diagramFiles().single { it.name == "top b FSM" }
        wantedPalette = DotPalette.DARK
        a.paletteChanged(DotPalette.DARK)
        b.paletteChanged(DotPalette.DARK)
        assertEquals(2, regenStarted.size)
        regenPipeline = { _, _, _, _, _ ->
            ok(diagram("top a FSM", listOf("new a"), DotPalette.DARK), diagram("top b FSM", listOf("new b"), DotPalette.DARK))
        }
        val notes = collectNotifications { regenStarted.toList().forEach { runRegen(it) } }
        assertTrue(notes.toString(), notes.isEmpty())
        assertEquals(listOf("new a"), a.diagram.notes)
        assertEquals(listOf("new b"), b.diagram.notes)
    }

    fun testOpeningSeveralOutdatedTabsRegeneratesEachOfThem() {
        wantedPalette = DotPalette.DARK
        runTask(
            task(SchematicMode.FSM) { _, _, _, _, _ ->
                ok(diagram("top a FSM", listOf("old a")), diagram("top b FSM", listOf("old b")))
            },
        )
        val a = diagramFiles().single { it.name == "top a FSM" }
        val b = diagramFiles().single { it.name == "top b FSM" }
        assertEquals(regenStarted.toString(), 2, regenStarted.size)
        regenPipeline = { _, _, _, _, _ ->
            ok(diagram("top a FSM", listOf("new a"), DotPalette.DARK), diagram("top b FSM", listOf("new b"), DotPalette.DARK))
        }
        val notes = collectNotifications { regenStarted.toList().forEach { runRegen(it) } }
        assertTrue(notes.toString(), notes.isEmpty())
        assertEquals(listOf("new a"), a.diagram.notes)
        assertEquals(listOf("new b"), b.diagram.notes)
    }

    fun testARegenerationThatCannotStartDoesNotKeepTheTabsFromOpening() {
        wantedPalette = DotPalette.DARK
        var starts = 0
        val regen = DiagramRegen(
            "top", SchematicMode.FSM, { wantedPalette }, { { _, _, _, _, _ -> throw AssertionError("not run") } },
            { starts++; throw IllegalStateException("cannot start") },
        )
        val t = SchematicTask(
            project, "top", SchematicMode.FSM, buildFile, DotPalette.LIGHT,
            { _, _, _, _, _ -> ok(diagram("top a FSM", listOf("old a")), diagram("top b FSM", listOf("old b"))) },
            { it.putUserData(FileEditorProvider.KEY, RtlumeDiagramEditorProvider()) },
            regen,
        )
        try {
            runTask(t)
        } catch (e: IllegalStateException) {
            assertEquals("cannot start", e.message)
        }
        assertEquals(1, starts)
        assertEquals(setOf("top a FSM", "top b FSM"), diagramFiles().map { it.name }.toSet())
    }

    fun testSamePaletteEventWhileRegeneratingStartsNothingMore() {
        wantedPalette = DotPalette.DARK
        runTask(task { _, _, _, _, _ -> ok(diagram(notes = listOf("light"), palette = DotPalette.LIGHT)) })
        val file = diagramFiles().single()
        assertEquals(1, regenStarted.size)
        // A same-color event (a font or zoom change fires the LAF listener too) before the regeneration ends.
        file.paletteChanged(DotPalette.DARK)
        assertEquals(1, regenStarted.size)
        regenPipeline = { _, _, _, _, _ -> ok(diagram(notes = listOf("dark"), palette = DotPalette.DARK)) }
        runRegen(regenStarted[0])
        assertEquals(listOf("dark"), file.diagram.notes)
    }

    fun testBackAndForthDoesNotRegenerateAndDropsTheInFlightResult() {
        val file = openTab()
        wantedPalette = DotPalette.DARK
        file.paletteChanged(DotPalette.DARK)
        assertEquals(1, regenStarted.size)
        // Back to LIGHT: the tab still shows LIGHT, so no task starts and no notification comes.
        wantedPalette = DotPalette.LIGHT
        val notes = collectNotifications {
            file.paletteChanged(DotPalette.LIGHT)
            assertEquals(1, regenStarted.size)
            // The DARK regeneration finishes now: superseded, dropped.
            regenPipeline = { _, _, _, _, _ -> ok(diagram(notes = listOf("dark"), palette = DotPalette.DARK)) }
            runRegen(regenStarted[0])
        }
        assertTrue(notes.toString(), notes.isEmpty())
        assertEquals(listOf("old"), file.diagram.notes)
        assertEquals(DotPalette.LIGHT, file.diagram.palette)
    }

    /** The default `start` (the real progress manager) and the default `pipelineFor` (the real runner on fakes). */
    fun testThemeChangeRunsThroughTheRealProgressManagerAndRunner() {
        fun res(path: String) = javaClass.getResource("/schematic/$path")!!.readText()
        Files.writeString(work.resolve("top.json"), res("top.json"))
        Files.writeString(work.resolve("schem.svg"), res("view/schem.svg"))
        Files.writeString(work.resolve("schem.json"), res("view/schem.json"))
        fun sh(s: String) = s.replace('§', '$')
        fakeYosys.install(
            sh(
                """
                out=; prev=
                for a in "§@"; do
                  if [ "§prev" = -p ]; then
                    case "§a" in 'write_json "'*) out=§{a#'write_json "'}; out=§{out%'"'};; esac
                  fi
                  prev=§a
                done
                cp '${work.resolve("top.json")}' "§out"
                """.trimIndent() + "\n",
            ),
        )
        fakeDot.install(
            sh(
                """
                cat > /dev/null
                case "§1" in
                  -Tsvg) cat '${work.resolve("schem.svg")}';;
                  -Tjson) cat '${work.resolve("schem.json")}';;
                  *) exit 5;;
                esac
                """.trimIndent() + "\n",
            ),
        )
        // Only the palette source is a seam (the light fixture cannot switch the IDE theme).
        runTask(
            SchematicTask(
                project, "top", SchematicMode.SCHEMATIC, buildFile, DotPalette.LIGHT,
                { _, _, _, _, _ -> ok(diagram(notes = listOf("old"))) },
                { it.putUserData(FileEditorProvider.KEY, RtlumeDiagramEditorProvider()) },
                DiagramRegen("top", SchematicMode.SCHEMATIC, { wantedPalette }),
            ),
        )
        val file = diagramFiles().single()
        wantedPalette = DotPalette.DARK
        val seen = CopyOnWriteArrayList<Notification>()
        val notes = collectNotifications(seen) {
            file.paletteChanged(DotPalette.DARK)
            // A failed regeneration shows up as a notification: stop waiting then, and say what it was.
            PlatformTestUtil.waitWithEventsDispatching(
                "the tab never took the dark diagram",
                { file.diagram.palette == DotPalette.DARK || seen.isNotEmpty() },
                20,
            )
        }
        assertTrue(notes.joinToString { it.content }, notes.isEmpty())
        assertEquals(DotPalette.DARK, file.diagram.palette)
        assertEquals("top schematic", file.diagram.title)
        assertEquals(res("view/schem.svg"), file.diagram.svg)
        assertFalse(RtlumeSchematicState.getInstance(project).running.get())
    }
}
