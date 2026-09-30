package dev.rtlume.lint

import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.module.Module
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightProjectDescriptor
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.exec.RtlumeExecutableWarmup
import dev.rtlume.lsp.RtlumeLspNotificationState
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Drives a real verible-verilog-lint process end-to-end through
 * [dev.rtlume.RtlumePlatformTestCase.myFixture]'s `doHighlighting()`, which
 * runs [RtlumeVeribleLintAnnotator] the same way the daemon does (PLAN.md §4
 * M3c spec 3).
 *
 * Requires verible-verilog-lint on PATH; fails (does not skip) if it's
 * missing, same rule as [dev.rtlume.format.RtlumeRealVeribleFormatTest].
 */
class RtlumeRealVeribleLintTest : RtlumePlatformTestCase() {

    /**
     * The light fixture's module source root - what
     * [dev.rtlume.project.RtlumeProjectPaths.projectRoot] (via
     * [com.intellij.openapi.project.BaseProjectDirectories]) resolves to, and
     * where [com.intellij.testFramework.fixtures.BasePlatformTestCase.myFixture]'s
     * `addFileToProject` places files by default (its `usePlatformSourceRoot`
     * temp-dir fixture delegates to it) - is normally an in-memory
     * `temp:///src` [com.intellij.testFramework.LightProjectDescriptor]
     * creates unconditionally in `temp:///`, independent of which
     * [com.intellij.testFramework.fixtures.TempDirTestFixture] a test uses
     * (confirmed: swapping in a real-disk [TempDirTestFixtureImpl] alone
     * still left `projectRoot` at `temp:///src`, and `addFileToProject`
     * writing to a real-disk directory *not* under it, so the annotator's
     * `--rules_config` lookup and this test's file layout no longer agreed).
     *
     * [testRulesConfigDisablesRule] needs `--rules_config` to actually reach
     * verible (a real process, unaware of the IDE's VFS), which needs the
     * project root itself on real disk - so this overrides just source-root
     * creation to point there, the smallest change that keeps `projectRoot`
     * and where files land in agreement (M3c 第 1 輪冷讀 item 1).
     *
     * Scoped to only [testRulesConfigDisablesRule] via [getTestName]: giving
     * every test in this class a real-disk source root made
     * `testSyntaxErrorFileProducesNoLintWarnings` flaky (slang-server itself
     * - a separate LSP diagnostics pipeline, not verible - behaves
     * differently once the file backing it is a real path instead of the
     * light fixture's in-memory `temp:` VFS). Every other test keeps the
     * default (singleton, cached) descriptor.
     */
    override fun getProjectDescriptor(): LightProjectDescriptor =
        if (getTestName(false) == "RulesConfigDisablesRule") {
            object : LightProjectDescriptor() {
                override fun createSourceRoot(module: Module, srcPath: String): VirtualFile {
                    val dir = File(System.getProperty("user.dir"), "build/tmp/rtlumeLintTest/$srcPath")
                    dir.mkdirs()
                    return LocalFileSystem.getInstance().refreshAndFindFileByIoFile(dir)
                        ?: error("failed to find real-disk source root at $dir")
                }
            }
        } else {
            LightProjectDescriptor.EMPTY_PROJECT_DESCRIPTOR
        }

    override fun setUp() {
        super.setUp()
        val resolution = RtlumeVeribleLintPathResolver.resolve()
        if (resolution !is RtlumeExecutablePathResolver.Resolution.Found) {
            fail("verible-verilog-lint not found on PATH (dev/fetch-verible.sh downloads it); this test must fail, not skip.")
        }
        // PLAN.md M9: absorb the Gatekeeper first-exec scan outside the product's lint timeout.
        RtlumeExecutableWarmup.warmUp((resolution as RtlumeExecutablePathResolver.Resolution.Found).path)
        RtlumeLspNotificationState.getInstance(project).reset()
    }

    override fun tearDown() {
        try {
            RtlumeSettings.getInstance().veribleLintPath = ""
            RtlumeProjectSettings.getInstance(project).veribleLintEnabled = false
            RtlumeLspNotificationState.getInstance(project).reset()
        } finally {
            super.tearDown()
        }
    }

    private fun highlight(name: String, text: String): List<com.intellij.codeInsight.daemon.impl.HighlightInfo> {
        val psiFile = myFixture.addFileToProject(name, text)
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        return myFixture.doHighlighting()
    }

    private fun lintWarnings(highlights: List<com.intellij.codeInsight.daemon.impl.HighlightInfo>) =
        highlights.filter { it.severity == HighlightSeverity.WARNING }

    /**
     * PLAN.md §4 M3c spec 3: "開啟時違規出現在正確位置、帶 rule 名稱". Uses
     * `line-length` rather than `module-filename`: content is sent over
     * stdin as `-` (M3c spec 2), so a rule that compares the module name
     * against the (nonexistent) file name never fires - confirmed by running
     * the local binary directly (see M3c report's colEnd finding).
     */
    fun testViolationAppearsAtCorrectRangeWithRuleName() {
        RtlumeProjectSettings.getInstance(project).veribleLintEnabled = true
        val text = overlongLineText()
        val highlights = highlight("lt_enabled.sv", text)

        val warning = lintWarnings(highlights).firstOrNull { it.description.contains("line-length") }
        assertNotNull("expected a line-length lint warning, got: ${highlights.map { it.description }}", warning)
        val line2Start = text.indexOf('\n') + 1
        val line2End = text.indexOf('\n', line2Start)
        // colEnd (128) is inclusive and 1-based; the offset just past it (0-based, exclusive) is the same number.
        assertEquals(line2Start + 100, warning!!.startOffset)
        assertEquals(line2Start + 128, warning.endOffset)
        assertEquals(line2End, warning.endOffset)
    }

    /**
     * M3c 第 1 輪冷讀 item 2: verible counts `col` in Unicode codepoints, not
     * UTF-16 code units - a non-BMP character (here, an emoji in a block
     * comment) earlier on the line must not throw off
     * [RtlumeVeribleLintAnnotator.toTextRange]'s [com.intellij.openapi.editor.Document]
     * offset, which is UTF-16. Uses `no-tabs` rather than `line-length`: its
     * violation column is the tab character's own position, a single exact
     * codepoint rather than a length threshold verible may compute with its
     * own (possibly width-aware) column arithmetic - confirmed empirically:
     * a `line-length` violation on an equivalent emoji-prefixed line reported
     * a start column inconsistent with simple codepoint counting, whereas
     * `no-tabs` always lands exactly on the tab.
     */
    fun testEmojiBeforeViolationUsesUtf16Offset() {
        RtlumeProjectSettings.getInstance(project).veribleLintEnabled = true
        // "🎉" (U+1F389) is a single codepoint but a UTF-16 surrogate pair.
        val text = "module lt;\n  /* 🎉 */\twire a;\nendmodule\n"
        val highlights = highlight("lt_emoji.sv", text)

        val warning = lintWarnings(highlights).firstOrNull { it.description.contains("no-tabs") }
        assertNotNull("expected a no-tabs lint warning, got: ${highlights.map { it.description }}", warning)
        val tabUtf16Offset = text.indexOf('\t')
        assertEquals(tabUtf16Offset, warning!!.startOffset)
        assertEquals(tabUtf16Offset + 1, warning.endOffset)
    }

    /** PLAN.md §4 M3c spec 3: "關閉時沒有". */
    fun testNoWarningsWhenDisabled() {
        RtlumeProjectSettings.getInstance(project).veribleLintEnabled = false
        val highlights = highlight("lt_disabled.sv", overlongLineText())
        assertTrue(
            "expected no lint warnings when disabled, got: ${lintWarnings(highlights).map { it.description }}",
            lintWarnings(highlights).isEmpty(),
        )
    }

    /** PLAN.md §4 M3c spec 3: ".svh 不跑". */
    fun testSvhFileIsNotLinted() {
        RtlumeProjectSettings.getInstance(project).veribleLintEnabled = true
        val highlights = highlight("lt_header.svh", overlongLineText())
        assertTrue(
            "expected no lint warnings for a .svh header, got: ${lintWarnings(highlights).map { it.description }}",
            lintWarnings(highlights).isEmpty(),
        )
    }

    /** PLAN.md §4 M3c spec 3: "語法錯誤不產生 lint 標記". */
    fun testSyntaxErrorFileProducesNoLintWarnings() {
        RtlumeProjectSettings.getInstance(project).veribleLintEnabled = true
        val highlights = highlight("lt_syntax_error.sv", "module bad;\n  wire a = ;\nendmodule\n")
        assertTrue(
            "expected no lint warnings for a syntax-error file, got: ${lintWarnings(highlights).map { it.description }}",
            lintWarnings(highlights).isEmpty(),
        )
    }

    /**
     * PLAN.md §4 M3c spec 3: ".rules.verible_lint 關掉某條規則後，那條不再出現".
     *
     * Also asserts a second, NOT-disabled violation (`no-tabs`, from the tab
     * character in [textWithTwoViolations]) still appears: without that,
     * this test can't tell "the config actually disabled line-length" apart
     * from "verible didn't run at all" (M3c 第 1 輪冷讀 item 1) - which is what
     * the first version of this test actually measured, since its
     * `--rules_config` path (`temp:///...`) doesn't exist on real disk and
     * makes verible exit nonzero with zero violations, indistinguishable
     * from a working config from `lintWarnings(...).none { ... }` alone.
     */
    fun testRulesConfigDisablesRule() {
        RtlumeProjectSettings.getInstance(project).veribleLintEnabled = true
        val text = textWithTwoViolations()
        val psiFile = myFixture.addFileToProject("lt_rules_config.sv", text)
        val root: VirtualFile = psiFile.virtualFile.parent
        WriteAction.runAndWait<RuntimeException> {
            val rulesFile = root.createChildData(this, ".rules.verible_lint")
            rulesFile.setBinaryContent("-line-length\n".toByteArray(StandardCharsets.UTF_8))
        }

        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        val highlights = myFixture.doHighlighting()
        val descriptions = lintWarnings(highlights).map { it.description }

        assertTrue(
            "expected line-length to be disabled by .rules.verible_lint, got: $descriptions",
            descriptions.none { it.contains("line-length") },
        )
        assertTrue(
            "expected no-tabs (not disabled by .rules.verible_lint) to still fire, got: $descriptions",
            descriptions.any { it.contains("no-tabs") },
        )
    }

    /**
     * M3c 第 2 輪冷讀 item 1: on the default light fixture's in-memory
     * `temp:///src` project root (unlike [testRulesConfigDisablesRule]'s
     * real-disk one), a `.rules.verible_lint` at that root has no usable nio
     * path, so [RtlumeVeribleLintAnnotator.collectInformation] must skip
     * passing `--rules_config` rather than hand verible a `temp:///...` path
     * it can't open - which would make the whole lint run fail silently
     * (`doAnnotate`'s catch-all returning null) instead of just running
     * without the config. Asserts the line-length violation the disabled-rule
     * config *would* have suppressed still appears, proving verible actually
     * ran.
     */
    fun testUnusableRulesConfigOnInMemoryFsIsSkipped() {
        RtlumeProjectSettings.getInstance(project).veribleLintEnabled = true
        val text = overlongLineText()
        val psiFile = myFixture.addFileToProject("lt_in_memory_rules_config.sv", text)
        val root: VirtualFile = psiFile.virtualFile.parent
        WriteAction.runAndWait<RuntimeException> {
            val rulesFile = root.createChildData(this, ".rules.verible_lint")
            rulesFile.setBinaryContent("-line-length\n".toByteArray(StandardCharsets.UTF_8))
        }

        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        val highlights = myFixture.doHighlighting()

        val warning = lintWarnings(highlights).firstOrNull { it.description.contains("line-length") }
        assertNotNull(
            "expected line-length to still fire (in-memory .rules.verible_lint must be skipped, not passed to " +
                "verible), got: ${highlights.map { it.description }}",
            warning,
        )
    }

    /** A single overlong line reliably trips the `line-length` rule (100-column default) regardless of file name. */
    private fun overlongLineText(): String = "module lt;\n  wire " + "a".repeat(120) + ";\nendmodule\n"

    /** [overlongLineText] plus a tab-indented declaration, which reliably trips `no-tabs` too. */
    private fun textWithTwoViolations(): String = "module lt;\n\twire b;\n  wire " + "a".repeat(120) + ";\nendmodule\n"
}
