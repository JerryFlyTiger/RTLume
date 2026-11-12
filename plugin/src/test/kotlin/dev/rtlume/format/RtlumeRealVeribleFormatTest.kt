package dev.rtlume.format

import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.codeStyle.CodeStyleManager
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.exec.RtlumeExecutableWarmup
import dev.rtlume.lsp.RtlumeLspNotificationState
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.settings.RtlumeSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Drives a real verible-verilog-format process end-to-end through
 * `CodeStyleManager` (PLAN.md §4 M3b spec 5) - the same entry point
 * "Reformat Code" uses, so a passing [testWholeFileFormatReindents] also
 * covers spec 5's last bullet: RTLume's service (not LSP, which has
 * formatting disabled - [dev.rtlume.lsp.RtlumeLspClientDescriptor]'s
 * `LspFormattingDisabled`) is the one that actually ran.
 *
 * Requires verible-verilog-format on PATH; fails (does not skip) if it's
 * missing, same rule as [dev.rtlume.lsp.RtlumeLspIntegrationTest] for
 * slang-server.
 */
class RtlumeRealVeribleFormatTest : RtlumePlatformTestCase() {

    override fun setUp() {
        super.setUp()
        val resolution = RtlumeVeribleFormatPathResolver.resolve()
        if (resolution !is RtlumeExecutablePathResolver.Resolution.Found) {
            fail("verible-verilog-format not found on PATH (dev/fetch-verible.sh downloads it); this test must fail, not skip.")
        }
        // PLAN.md M9: absorb the Gatekeeper first-exec scan outside the product's format timeout.
        RtlumeExecutableWarmup.warmUp((resolution as RtlumeExecutablePathResolver.Resolution.Found).path)
        RtlumeLspNotificationState.getInstance(project).reset()
    }

    override fun tearDown() {
        try {
            RtlumeSettings.getInstance().veribleFormatPath = ""
            RtlumeProjectSettings.getInstance(project).formatFlagfile = ""
            RtlumeLspNotificationState.getInstance(project).reset()
        } finally {
            super.tearDown()
        }
    }

    private fun reformat(fileName: String, text: String): String {
        val psiFile = myFixture.addFileToProject(fileName, text)
        WriteCommandAction.runWriteCommandAction(project) {
            CodeStyleManager.getInstance(project).reformat(psiFile)
            PsiDocumentManager.getInstance(project).commitAllDocuments()
        }
        return psiFile.text
    }

    /**
     * `AsyncFormattingRequest.onError` surfaces through
     * `FormattingNotificationServiceImpl`, which in a headless environment
     * (true for this test JVM) doesn't post a platform [Notification] -
     * it just prints `"$title: $message"` to [System.err]
     * ([com.intellij.formatting.service.FormattingNotificationServiceImpl]'s
     * `logIfHeadlessOrRun`) - so that's what a test has to observe instead to
     * tell an `onTextReady` no-op apart from an actual `onError` call.
     */
    private fun captureSystemErr(block: () -> Unit): String {
        val original = System.err
        val captured = ByteArrayOutputStream()
        System.setErr(PrintStream(captured))
        try {
            block()
        } finally {
            System.setErr(original)
        }
        return captured.toString()
    }

    private fun reformatRange(fileName: String, text: String, start: Int, end: Int): String {
        val psiFile = myFixture.addFileToProject(fileName, text)
        WriteCommandAction.runWriteCommandAction(project) {
            CodeStyleManager.getInstance(project).reformatRange(psiFile, start, end)
            PsiDocumentManager.getInstance(project).commitAllDocuments()
        }
        return psiFile.text
    }

    fun testWholeFileFormatReindents() {
        val result = reformat("wf.sv", "module   foo;\nendmodule\n")
        assertEquals("module foo;\nendmodule\n", result)
    }

    /**
     * PLAN.md §4 M3b spec 5: "範圍格式化只改範圍內的行". Line 3 is deliberately
     * an `assign`, not another `wire` declaration: two consecutive `wire`
     * declarations form an alignment group that verible silently skips
     * entirely unless the whole group is in range (PLAN.md §4 M3 開工前偵察's
     * "範圍切在一組對齊的宣告中間時，整組靜默跳過" - confirmed the same applies
     * even to a single-line group when only *part* of a multi-statement
     * declaration group is requested).
     */
    fun testRangeFormatOnlyChangesLinesInRange() {
        val text = "module foo;\n  wire   a;\n  assign   a = 1;\nendmodule\n"
        val startOfLine2 = text.indexOf("wire   a")
        val endOfLine2 = text.indexOf(";", startOfLine2) + 1
        val result = reformatRange("rf.sv", text, startOfLine2, endOfLine2)
        assertTrue("expected line 2 reformatted, got: $result", result.contains("wire a;"))
        assertTrue("expected line 3 left alone, got: $result", result.contains("assign   a = 1;"))
    }

    /**
     * Guards `--failsafe_success=false`: without it, a syntax error exits 0
     * with the original text on stdout, which would look like a no-op
     * success instead of a reported failure (PLAN.md §4 M3 開工前偵察).
     *
     * The document-unchanged assertion alone doesn't tell that apart from a
     * legitimate no-op `onTextReady(null)` (item 5): without the flag,
     * verible's stdout for a syntax error is the original text byte-for-byte
     * too, so `onTextReady(stdout)` would also leave the document unchanged
     * and this test would still pass. The [captureSystemErr] assertion below
     * is what actually distinguishes "formatting silently succeeded" from
     * "formatting reported an error" (PLAN.md §4 M3b 第 1 輪冷讀 item 2).
     */
    fun testSyntaxErrorLeavesDocumentUnchanged() {
        val original = "module foo\n"
        var result = ""
        val stderr = captureSystemErr { result = reformat("se.sv", original) }
        assertEquals(original, result)
        assertTrue("expected an onError report on stderr, got: $stderr", stderr.contains("RTLume"))
    }

    /**
     * PLAN.md §4 M3b spec 5: "--flagfile 生效（例如 --indentation_spaces=4）".
     * Neither `File.createTempFile` (its default directory) nor the light
     * fixture's own temp directory are real filesystem locations in this
     * test JVM (both resolve to a fake `temp:` VFS scheme) - real disk is
     * required since verible-verilog-format is a real external process,
     * so this writes under the Gradle test JVM's working directory
     * (`<module>/build`, already gitignored) instead, and deletes the file
     * afterwards.
     */
    fun testFlagfileTakesEffect() {
        val flagDir = File(System.getProperty("user.dir"), "build/tmp/rtlumeFormatTest")
        flagDir.mkdirs()
        val flagfile = File(flagDir, "format.flags")
        flagfile.writeText("--indentation_spaces=4\n")
        try {
            RtlumeProjectSettings.getInstance(project).formatFlagfile = flagfile.absolutePath

            val result = reformat("ff.sv", "module foo;\n  wire a;\nendmodule\n")
            assertTrue("expected 4-space indent from --flagfile, got: $result", result.contains("    wire a;"))
        } finally {
            flagfile.delete()
        }
    }

    /** PLAN.md §4 M3b spec 5: "執行檔路徑不存在：有錯誤、文件不變". */
    fun testMissingExecutableLeavesDocumentUnchangedAndNotifies() {
        val missingPath = File(myFixture.tempDirFixture.tempDirPath, "does-not-exist").absolutePath
        RtlumeSettings.getInstance().veribleFormatPath = missingPath

        val notifications = CopyOnWriteArrayList<Notification>()
        val disposable = Disposer.newDisposable()
        val original = "module   foo;\nendmodule\n"
        val result = try {
            project.messageBus.connect(disposable).subscribe(
                Notifications.TOPIC,
                object : Notifications {
                    override fun notify(notification: Notification) {
                        notifications.add(notification)
                    }
                },
            )
            reformat("me.sv", original)
        } finally {
            Disposer.dispose(disposable)
        }

        assertEquals("expected verible-verilog-format not to run at all", original, result)
        assertTrue(
            "expected a 'Configure…' notification mentioning the missing path",
            notifications.any { it.content.contains(missingPath) && it.actions.any { a -> a.templateText == "Configure…" } },
        )
    }
}
