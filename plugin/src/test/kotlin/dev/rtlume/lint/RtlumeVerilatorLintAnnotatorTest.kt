package dev.rtlume.lint

import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.lint.RtlumeVerilatorLintAnnotator.Info
import dev.rtlume.lint.RtlumeVerilatorLintService.Outcome
import dev.rtlume.lsp.RtlumeLspNotificationState
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * PLAN.md M11-C2: [RtlumeVerilatorLintAnnotator]. The G2-G4 pure functions are tested
 * directly; the integration tests run a fake `verilator` shell script through the real
 * service and highlighting pass.
 */
class RtlumeVerilatorLintAnnotatorTest : RtlumePlatformTestCase() {

    private lateinit var dir: File
    private lateinit var service: RtlumeVerilatorLintService
    private var savedEnabled = false
    private lateinit var savedSource: RtlumeCompilationSource
    private lateinit var savedBuildFile: String
    private lateinit var savedPath: String
    private lateinit var savedRootProvider: () -> Path?
    private var savedTimeoutMs = 0

    override fun setUp() {
        super.setUp()
        dir = Files.createTempDirectory("rtlume-verilator-annotator").toFile().canonicalFile
        VfsRootAccess.allowRootAccess(testRootDisposable, dir.path)
        service = RtlumeVerilatorLintService.getInstance(project)
        savedRootProvider = service.projectRootProvider
        savedTimeoutMs = service.timeoutMs
        service.timeoutMs = 60_000
        service.clearCacheForTest()
        service.projectRootProvider = { dir.toPath() }
        val settings = RtlumeProjectSettings.getInstance(project)
        savedEnabled = settings.verilatorLintEnabled
        savedSource = settings.compilationSource
        savedBuildFile = settings.buildFile
        savedPath = RtlumeSettings.getInstance().verilatorPath
        RtlumeLspNotificationState.getInstance(project).reset()
    }

    override fun tearDown() {
        try {
            service.clearCacheForTest()
            val settings = RtlumeProjectSettings.getInstance(project)
            settings.verilatorLintEnabled = savedEnabled
            settings.compilationSource = savedSource
            settings.buildFile = savedBuildFile
            RtlumeSettings.getInstance().verilatorPath = savedPath
            service.timeoutMs = savedTimeoutMs
            service.projectRootProvider = savedRootProvider
            RtlumeLspNotificationState.getInstance(project).reset()
            dir.deleteRecursively()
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

    private fun msg(
        isError: Boolean = false,
        code: String? = "WIDTH",
        path: String? = "/p/a.sv",
        line: Int? = 1,
        column: Int? = 1,
        markerLength: Int? = 1,
        text: String = "t",
    ) = RtlumeVerilatorMessage(isError, code, path, line, column, markerLength, text)

    private val info get() = Info(project, "/p/a.sv", null)

    // --- G2 -------------------------------------------------------------------------

    fun testNullOutcomeIsSilent() {
        val n = collectNotifications { assertNull(RtlumeVerilatorLintAnnotator.resultFor(info, null)) }
        assertTrue(n.isEmpty())
    }

    fun testDisabledIsSilent() {
        val n = collectNotifications { assertNull(RtlumeVerilatorLintAnnotator.resultFor(info, Outcome.Disabled)) }
        assertTrue(n.isEmpty())
    }

    fun testNotFoundNotifiesWithConfiguredPath() {
        val n = collectNotifications {
            assertNull(RtlumeVerilatorLintAnnotator.resultFor(info, Outcome.NotFound("/no/such/verilator")))
        }
        assertEquals(1, n.size)
        assertTrue(n.single().content, n.single().content.contains("/no/such/verilator"))
    }

    fun testNeedsBuildFileNotifies() {
        val n = collectNotifications { assertNull(RtlumeVerilatorLintAnnotator.resultFor(info, Outcome.NeedsBuildFile)) }
        assertEquals(1, n.size)
        assertTrue(n.single().content, n.single().content.contains("needs a build file"))
    }

    fun testSkippedDoesNotNotify() {
        val n = collectNotifications { assertNull(RtlumeVerilatorLintAnnotator.resultFor(info, Outcome.Skipped("why"))) }
        assertTrue(n.isEmpty())
    }

    fun testConfigProblemNotifiesWithText() {
        val n = collectNotifications {
            assertNull(RtlumeVerilatorLintAnnotator.resultFor(info, Outcome.ConfigProblem("bad option")))
        }
        assertEquals(1, n.size)
        assertTrue(n.single().content, n.single().content.contains("bad option"))
    }

    fun testMessagesAreFilteredAndDoNotNotify() {
        val own = msg(text = "own")
        val other = msg(path = "/p/b.sv", text = "other")
        val n = collectNotifications {
            assertEquals(listOf(own), RtlumeVerilatorLintAnnotator.resultFor(info, Outcome.Messages(listOf(other, own))))
        }
        assertTrue(n.isEmpty())
    }

    // --- G3 -------------------------------------------------------------------------

    private fun own(m: RtlumeVerilatorMessage, path: String = "/p/a.sv", nio: Path? = null) =
        RtlumeVerilatorLintAnnotator.isOwnWarning(m, path, nio)

    fun testOwnWarningAccepted() = assertTrue(own(msg()))

    fun testErrorRejected() = assertFalse(own(msg(isError = true)))

    fun testNullCodeRejected() = assertFalse(own(msg(code = null)))

    fun testNullPathRejected() = assertFalse(own(msg(path = null)))

    fun testNullLineRejected() = assertFalse(own(msg(line = null)))

    fun testOtherPathRejected() = assertFalse(own(msg(path = "/p/b.sv")))

    fun testStringComparisonWithoutNioPath() {
        assertFalse(own(msg(path = "/p/../p/a.sv"), nio = null))
    }

    fun testNormalizedPathsAreEqual() {
        assertTrue(own(msg(path = "/p/x/../a.sv"), nio = Path.of("/p/./a.sv")))
    }

    fun testSymlinkedPathsAreEqualViaRealPath() {
        val real = File(dir, "real").apply { mkdirs() }
        val file = File(real, "a.sv").apply { writeText("x") }
        val link = File(dir, "link")
        Files.createSymbolicLink(link.toPath(), real.toPath())
        val viaLink = File(link, "a.sv").path
        assertTrue(own(msg(path = viaLink), path = file.path, nio = file.toPath()))
    }

    fun testDifferentExistingFilesAreNotEqual() {
        val a = File(dir, "a.sv").apply { writeText("x") }
        val b = File(dir, "b.sv").apply { writeText("x") }
        assertFalse(own(msg(path = b.path), path = a.path, nio = a.toPath()))
    }

    fun testNonexistentDifferentPathsAreNotEqualAndDoNotThrow() {
        assertFalse(own(msg(path = "/nope/x.sv"), nio = Path.of("/nope/y.sv")))
    }

    fun testRelativePathResolvesAgainstBaseDir() {
        assertTrue(RtlumeVerilatorLintAnnotator.samePath("h.svh", "/d/h.svh", Path.of("/d/h.svh"), Path.of("/d")))
    }

    fun testRelativePathInSubdirIsNotTheRootFile() {
        assertFalse(RtlumeVerilatorLintAnnotator.samePath("sub/h.svh", "/d/h.svh", Path.of("/d/h.svh"), Path.of("/d")))
    }

    fun testRelativePathWithoutBaseDirIsNotEqual() {
        // baseDir == null: the relative path is used as is (never resolved, never !!), so it is not the absolute file.
        assertFalse(RtlumeVerilatorLintAnnotator.samePath("h.svh", "/d/h.svh", Path.of("/d/h.svh"), null))
        assertFalse(own(msg(path = "sub/a.sv"), path = "/p/sub/a.sv", nio = Path.of("/p/sub/a.sv")))
    }

    fun testIdenticalMessagesAreDeduplicated() {
        val own = msg(text = "own")
        val result = RtlumeVerilatorLintAnnotator.resultFor(info, Outcome.Messages(listOf(own, own.copy())))
        assertEquals(listOf(own), result)
    }

    fun testInvalidMessagePathIsNotEqual() {
        assertFalse(own(msg(path = "/p/a\u0000.sv"), nio = Path.of("/p/a.sv")))
    }

    // --- G4 -------------------------------------------------------------------------

    private fun position(text: String, m: RtlumeVerilatorMessage) =
        RtlumeVerilatorLintAnnotator.toPosition(EditorFactory.getInstance().createDocument(text), m)

    fun testLineZeroDropped() = assertNull(position("abc\n", msg(line = 0)))

    fun testNegativeLineDropped() = assertNull(position("abc\n", msg(line = -1)))

    fun testLinePastEndDropped() {
        // "abc\n" has two lines (the second empty)
        assertNull(position("abc\n", msg(line = 3)))
        assertNotNull(position("abc\n", msg(line = 2)))
    }

    fun testColumnNullMarksWholeLine() {
        val p = position("ab\n  cd\nef", msg(line = 2, column = null))!!
        assertEquals(3, p.range.startOffset)
        assertEquals(7, p.range.endOffset)
        assertFalse(p.afterEndOfLine)
    }

    fun testColumnAndMarkerLength() {
        val p = position("ab\nxxabcdyy\n", msg(line = 2, column = 3, markerLength = 4))!!
        assertEquals(5, p.range.startOffset)
        assertEquals(9, p.range.endOffset)
    }

    fun testEmptyLineIsZeroLengthAtLineStartAfterEol() {
        val p = position("ab\n\ncd", msg(line = 2, column = 1))!!
        assertEquals(3, p.range.startOffset)
        assertEquals(3, p.range.endOffset)
        assertTrue(p.afterEndOfLine)
    }

    fun testEmptyLineWithNullColumnIsAfterEol() {
        val p = position("ab\n\ncd", msg(line = 2, column = null))!!
        assertTrue(p.range.isEmpty)
        assertTrue(p.afterEndOfLine)
    }

    fun testChineseLineColumnIsByteBased() {
        // "中文" is 6 bytes; byte column 7 is the 'a'.
        val p = position("中文ab", msg(column = 7, markerLength = 1))!!
        assertEquals(2, p.range.startOffset)
        assertEquals(3, p.range.endOffset)
    }

    fun testMarkerPastLineEndIsCut() {
        val p = position("ab\ncdef\n", msg(line = 2, column = 3, markerLength = 50))!!
        assertEquals(5, p.range.startOffset)
        assertEquals(7, p.range.endOffset)
    }

    fun testColumnPastLineEndMarksWholeLine() {
        val p = position("ab\ncd\n", msg(line = 2, column = 40))!!
        assertEquals(3, p.range.startOffset)
        assertEquals(5, p.range.endOffset)
    }

    // --- integration ----------------------------------------------------------------

    private fun installFake(stderrBody: String, exitCode: Int = 0) {
        FakeVerilator.install("$stderrBody\nexit $exitCode\n")
        RtlumeSettings.getInstance().verilatorPath = FakeVerilator.script.path
    }

    /**
     * The one fake `verilator` executable of this JVM. macOS (AppleSystemPolicy -> syspolicyd) assesses every newly
     * created executable on its first exec, in one queue shared with every other build on the machine; that wait
     * has exceeded the service's 60 s timeout (lint() -> null -> 0 annotations). Writing a new script per test paid
     * it inside the timeout. Here only [script] is ever exec'd, warmed up once; each test only rewrites the body it
     * sources, which is a read, not an exec.
     */
    private object FakeVerilator {
        private val home: File = Files.createTempDirectory("rtlume-fake-verilator").toFile().canonicalFile
        private val body = File(home, "body.sh")
        val script: File = File(home, "fake-verilator").apply {
            writeText("#!/bin/sh\n. '${body.path}'\n")
            setExecutable(true)
        }

        init {
            Runtime.getRuntime().addShutdownHook(Thread { home.deleteRecursively() })
            body.writeText("exit 3\n")
            val p = ProcessBuilder(script.path).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            if (!p.waitFor(5, TimeUnit.MINUTES)) {
                p.destroyForcibly()
                error("warm-up exec of ${script.path} did not finish in 5 min (macOS exec assessment stuck?)")
            }
            check(p.exitValue() == 3) { "warm-up exec of ${script.path} exited ${p.exitValue()}, expected the body's 3" }
        }

        fun install(text: String) = body.writeText(text)
    }

    private fun enableLint() {
        File(dir, "build.f").writeText("a.sv\n")
        val settings = RtlumeProjectSettings.getInstance(project)
        settings.compilationSource = RtlumeCompilationSource.BUILD_FILE
        settings.buildFile = File(dir, "build.f").absolutePath
        settings.verilatorLintEnabled = true
    }

    fun testHighlightingShowsWarningOfOpenFileOnly() {
        enableLint()
        myFixture.configureByText("a.sv", "module a;\n  wire [3:0] w = 8'd1;\nendmodule\n")
        val path = myFixture.file.virtualFile.path
        installFake(
            "echo '%Warning-WIDTHTRUNC: $path:2:14: narrowed' >&2\n" +
                "echo '%Warning-WIDTHTRUNC: /elsewhere/b.sv:2:14: other file' >&2\n" +
                "echo '%Error-X: $path:1:1: an error' >&2",
        )
        val infos = myFixture.doHighlighting().filter { it.description?.startsWith("[verilator") == true }
        assertEquals(infos.toString(), 1, infos.size)
        val info = infos.single()
        assertEquals("[verilator WIDTHTRUNC] narrowed", info.description)
        assertEquals(HighlightSeverity.WARNING, info.severity)
        assertEquals(2, myFixture.editor.document.getLineNumber(info.startOffset) + 1)
        assertFalse("a non-empty range must not be afterEndOfLine", info.isAfterEndOfLine)
    }

    fun testHighlightingWithDisabledSettingShowsNothing() {
        myFixture.configureByText("a.sv", "module a;\nendmodule\n")
        val path = myFixture.file.virtualFile.path
        installFake("echo '%Warning-WIDTHTRUNC: $path:1:1: narrowed' >&2")
        val infos = myFixture.doHighlighting().filter { it.description?.startsWith("[verilator") == true }
        assertTrue(infos.toString(), infos.isEmpty())
    }

    /** The platform must accept the zero-length range + afterEndOfLine that G4 uses for an empty line. */
    fun testHighlightingEmptyLineWarningIsAccepted() {
        enableLint()
        myFixture.configureByText("a.sv", "module a;\n\nendmodule\n")
        val path = myFixture.file.virtualFile.path
        installFake("echo '%Warning-EMPTYLINE: $path:2:1: on empty line' >&2")
        val infos = myFixture.doHighlighting().filter { it.description?.startsWith("[verilator") == true }
        assertEquals(infos.toString(), 1, infos.size)
        assertEquals(2, myFixture.editor.document.getLineNumber(infos.single().startOffset) + 1)
        assertTrue("apply() must pass afterEndOfLine through", infos.single().isAfterEndOfLine)
    }

    // --- integration (repair round 1) -----------------------------------------------

    private fun highlightVerilator() =
        myFixture.doHighlighting().filter { it.description?.startsWith("[verilator") == true }

    private fun onDisk(file: File) = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)!!

    /** F1: verilator prints a cwd-relative path for a header found through its implicit "." include dir. */
    fun testRelativeHeaderPathInProjectRoot() {
        enableLint()
        val f = File(dir, "h.svh").apply { writeText("module a;\n  wire [3:0] w = 8'd1;\nendmodule\n") }
        installFake("echo '%Warning-WIDTHTRUNC: h.svh:2:14: narrowed' >&2")
        myFixture.configureFromExistingVirtualFile(onDisk(f))
        assertEquals(1, highlightVerilator().size)
    }

    /** The relative path resolves against the service's project root, not against the opened file's directory. */
    fun testRelativeHeaderPathInSubdirResolvesAgainstProjectRoot() {
        enableLint()
        val f = File(File(dir, "sub").apply { mkdirs() }, "h.svh")
            .apply { writeText("module a;\n  wire [3:0] w = 8'd1;\nendmodule\n") }
        installFake("echo '%Warning-WIDTHTRUNC: sub/h.svh:2:14: narrowed' >&2")
        myFixture.configureFromExistingVirtualFile(onDisk(f))
        assertEquals(1, highlightVerilator().size)
    }

    /**
     * A real on-disk file goes through `toNioPathOrNull()` -> `Info.nioPath` (light `temp:` files never do).
     * Note: this stays green even if nioPath were passed as null (the path strings are then equal);
     * the nioPath wiring is guarded by [testOnDiskFileViaSymlink] and [testRelativeHeaderPathInProjectRoot].
     */
    fun testOnDiskFileSamePath() {
        enableLint()
        val f = File(dir, "a.sv").apply { writeText("module a;\n  wire [3:0] w = 8'd1;\nendmodule\n") }
        installFake("echo '%Warning-WIDTHTRUNC: ${f.path}:2:14: narrowed' >&2")
        myFixture.configureFromExistingVirtualFile(onDisk(f))
        assertEquals(1, highlightVerilator().size)
    }

    /** The message path differs from the VFS path only through a symlink: needs a non-null nioPath and toRealPath. */
    fun testOnDiskFileViaSymlink() {
        enableLint()
        val real = File(dir, "real").apply { mkdirs() }
        val f = File(real, "a.sv").apply { writeText("module a;\n  wire [3:0] w = 8'd1;\nendmodule\n") }
        Files.createSymbolicLink(File(dir, "link").toPath(), real.toPath())
        installFake("echo '%Warning-WIDTHTRUNC: ${f.path}:2:14: narrowed' >&2")
        myFixture.configureFromExistingVirtualFile(onDisk(File(File(dir, "link"), "a.sv")))
        assertEquals(1, highlightVerilator().size)
    }

    /** Guards the `language="Verilog"` registration in plugin.xml. */
    fun testVerilogFileIsRegistered() {
        enableLint()
        myFixture.configureByText("b.v", "module b;\n  wire [3:0] w = 8'd1;\nendmodule\n")
        installFake("echo '%Warning-WIDTHTRUNC: ${myFixture.file.virtualFile.path}:2:14: narrowed' >&2")
        assertEquals(1, highlightVerilator().size)
    }

    /** Headers are linted too (unlike verible). */
    fun testHeaderIsLinted() {
        enableLint()
        myFixture.configureByText("h.svh", "wire [3:0] w = 8'd1;\n")
        installFake("echo '%Warning-WIDTHTRUNC: ${myFixture.file.virtualFile.path}:1:14: narrowed' >&2")
        assertEquals(1, highlightVerilator().size)
    }

    /** `.vh` headers are linted too, like `.svh`. */
    fun testVhHeaderIsLinted() {
        enableLint()
        myFixture.configureByText("h.vh", "wire [3:0] w = 8'd1;\n")
        installFake("echo '%Warning-WIDTHTRUNC: ${myFixture.file.virtualFile.path}:1:14: narrowed' >&2")
        assertEquals(1, highlightVerilator().size)
    }

    /** A line past the end of the document is dropped, the rest still shows (guards `?: continue` in apply). */
    fun testOutOfRangeLineIsDroppedWithoutCrash() {
        enableLint()
        myFixture.configureByText("a.sv", "module a;\nendmodule\n")
        val path = myFixture.file.virtualFile.path
        installFake(
            "echo '%Warning-WIDTHTRUNC: $path:99:1: far away' >&2\necho '%Warning-WIDTHTRUNC: $path:1:1: ok' >&2",
        )
        assertEquals(1, highlightVerilator().size)
    }

    /** Guards `.range(position.range)`: start and end offsets, not the whole line. */
    fun testAnnotationCoversMarkedText() {
        enableLint()
        myFixture.configureByText("a.sv", "module a;\n  wire [3:0] w = 8'd1;\nendmodule\n")
        val path = myFixture.file.virtualFile.path
        installFake(
            "echo '%Warning-WIDTHTRUNC: $path:2:14: narrowed' >&2\n" +
                "echo '    2 |   wire [3:0] w = 8'\"'\"'d1;' >&2\n" +
                "echo '      |              ^~~~' >&2",
        )
        val info = highlightVerilator().single()
        assertEquals("w = ", myFixture.editor.document.text.substring(info.startOffset, info.endOffset))
    }

    /** The 3-argument overload (used by the daemon) must not be dropped or gated on `hasErrors`. */
    fun testThreeArgCollectInformationIsNotNull() {
        enableLint()
        myFixture.configureByText("a.sv", "module a;\nendmodule\n")
        val annotator = RtlumeVerilatorLintAnnotator()
        assertNotNull(annotator.collectInformation(myFixture.file, myFixture.editor, true))
        assertNotNull(annotator.collectInformation(myFixture.file, myFixture.editor, false))
    }
}
