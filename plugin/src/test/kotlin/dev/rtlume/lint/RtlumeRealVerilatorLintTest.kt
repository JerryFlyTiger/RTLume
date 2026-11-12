package dev.rtlume.lint

import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.exec.RtlumeExecutableWarmup
import dev.rtlume.lsp.RtlumeLspNotificationState
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * PLAN.md M11-C3a: drives a real `verilator --lint-only` end-to-end through
 * `doHighlighting()` -> [RtlumeVerilatorLintAnnotator] -> [RtlumeVerilatorLintService].
 *
 * Requires verilator on PATH; fails (does not skip) if it is missing, same rule as
 * [RtlumeRealVeribleLintTest].
 *
 * The service keeps its default `projectRootProvider` (not overridden): in the light fixture
 * the project root is the in-memory `temp:///src`, which has no nio path, so the default
 * provider returns null here. That still exercises the default provider's
 * `getBaseDirectories()` call on the background thread, but not a real working directory;
 * every path in the filelist and in verilator's output is therefore absolute.
 *
 * The fixture line triggers WIDTHTRUNC, which exists since Verilator 5.008 (WIDTH was split into
 * WIDTHTRUNC/WIDTHEXPAND); CI's Ubuntu 24.04 apt package is 5.020 and local is 5.052. Assertions on
 * the code are still only `startsWith("[verilator WIDTH")`, so a bare WIDTH would pass too.
 * Messages other than WIDTH* (e.g. UNUSEDSIGNAL on the same line, which -Wall also reports)
 * are ignored.
 */
class RtlumeRealVerilatorLintTest : RtlumePlatformTestCase() {

    private lateinit var dir: File
    private var savedEnabled = false
    private lateinit var savedSource: RtlumeCompilationSource
    private lateinit var savedBuildFile: String
    private lateinit var savedPath: String

    override fun setUp() {
        super.setUp()
        // Everything tearDown restores is saved before the not-found fail() below, so a failing
        // guard does not also throw UninitializedPropertyAccessException from tearDown.
        dir = Files.createTempDirectory("rtlume-real-verilator").toFile().canonicalFile
        VfsRootAccess.allowRootAccess(testRootDisposable, dir.path)
        RtlumeVerilatorLintService.getInstance(project).clearCacheForTest()
        val settings = RtlumeProjectSettings.getInstance(project)
        savedEnabled = settings.verilatorLintEnabled
        savedSource = settings.compilationSource
        savedBuildFile = settings.buildFile
        savedPath = RtlumeSettings.getInstance().verilatorPath
        RtlumeSettings.getInstance().verilatorPath = ""
        RtlumeLspNotificationState.getInstance(project).reset()

        // Resolved after verilatorPath is cleared, so this checks the PATH lookup the product will use.
        val resolution = RtlumeVerilatorPathResolver.resolve()
        if (resolution !is RtlumeExecutablePathResolver.Resolution.Found) {
            fail("verilator not found on PATH (brew install verilator / apt-get install verilator); this test must fail, not skip.")
        }
        // PLAN.md M9: absorb the Gatekeeper first-exec scan outside the product's lint timeout.
        RtlumeExecutableWarmup.warmUp((resolution as RtlumeExecutablePathResolver.Resolution.Found).path)
    }

    override fun tearDown() {
        try {
            RtlumeVerilatorLintService.getInstance(project).clearCacheForTest()
            val settings = RtlumeProjectSettings.getInstance(project)
            settings.verilatorLintEnabled = savedEnabled
            settings.compilationSource = savedSource
            settings.buildFile = savedBuildFile
            RtlumeSettings.getInstance().verilatorPath = savedPath
            RtlumeLspNotificationState.getInstance(project).reset()
            dir.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun enableLint(filelist: String) {
        val buildFile = File(dir, "build.f").apply { writeText(filelist) }
        val settings = RtlumeProjectSettings.getInstance(project)
        settings.compilationSource = RtlumeCompilationSource.BUILD_FILE
        settings.buildFile = buildFile.absolutePath
        settings.verilatorLintEnabled = true
    }

    private fun write(relative: String, text: String): File {
        val f = File(dir, relative)
        f.parentFile.mkdirs()
        f.writeText(text)
        return f
    }

    private fun open(file: File) {
        myFixture.configureFromExistingVirtualFile(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)!!)
    }

    private fun verilatorInfos(): List<HighlightInfo> =
        myFixture.doHighlighting().filter { it.description?.startsWith("[verilator") == true }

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

    private fun lineOf(info: HighlightInfo) = myFixture.editor.document.getLineNumber(info.startOffset) + 1

    /** A 4-bit wire initialised with an 8-bit constant: WIDTHTRUNC at `moduleLine + 1`. */
    private fun truncating(name: String) = "module $name;\n  wire [3:0] w = 8'd1;\nendmodule\n"

    fun testRealWarningBecomesAnnotation() {
        val a = write("a.sv", "// pad\n" + truncating("a"))
        enableLint("${a.path}\n")
        open(a)
        val width = verilatorInfos().filter { it.description.startsWith("[verilator WIDTH") }
        assertEquals(width.toString(), 1, width.size)
        assertTrue(width.single().description, Regex("""\[verilator WIDTH\w*] .+""").matches(width.single().description))
        assertEquals(HighlightSeverity.WARNING, width.single().severity)
        assertEquals(3, lineOf(width.single()))
    }

    fun testWarningInIncludedHeaderIsAnnotatedInHeader() {
        val h = write("inc/h.svh", truncating("h"))
        val a = write("a.sv", "`include \"h.svh\"\nmodule a;\nendmodule\n")
        enableLint("+incdir+${File(dir, "inc").path}\n${a.path}\n")
        open(h)
        val width = verilatorInfos().filter { it.description.startsWith("[verilator WIDTH") }
        assertEquals(width.toString(), 1, width.size)
        assertEquals(HighlightSeverity.WARNING, width.single().severity)
        assertEquals(2, lineOf(width.single()))
    }

    fun testWarningOfAnotherFileIsNotShownHere() {
        val a = write("a.sv", "module a;\nendmodule\n")
        val b = write("b.sv", truncating("b"))
        enableLint("${a.path}\n${b.path}\n")
        open(a)
        val here = verilatorInfos().filter { it.description.startsWith("[verilator WIDTH") }
        assertTrue("b.sv's warning must not appear in a.sv: $here", here.isEmpty())
        // Non-vacuous: the same run does report b.sv's warning once b.sv is the open file.
        open(b)
        val there = verilatorInfos().filter { it.description.startsWith("[verilator WIDTH") }
        assertEquals(there.toString(), 1, there.size)
        assertEquals(2, lineOf(there.single()))
    }

    fun testMissingFilelistEntryNotifiesAndAnnotatesNothing() {
        val a = write("a.sv", truncating("a"))
        enableLint("${a.path}\n${File(dir, "missing.sv").path}\n")
        open(a)
        val notifications = collectNotifications {
            val infos = verilatorInfos()
            assertTrue("a ConfigProblem must produce no annotations: $infos", infos.isEmpty())
        }
        val verilator = notifications.filter { it.content.startsWith("Verilator") }
        assertEquals(notifications.map { it.content }.toString(), 1, verilator.size)
        val content = verilator.single().content
        assertTrue(content, content.startsWith("Verilator lint failed:"))
        // Any ConfigProblem (e.g. a flag the CI's verilator rejects) also starts that way; tie it to the missing file.
        assertTrue(content, content.contains("missing.sv"))
    }
}
