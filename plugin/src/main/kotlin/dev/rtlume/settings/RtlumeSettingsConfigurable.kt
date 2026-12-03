package dev.rtlume.settings

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.dsl.builder.panel
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import dev.rtlume.lsp.RtlumeLspNotificationState
import org.jetbrains.annotations.TestOnly

private const val WAVEFORM_VIEWER_COMMENT =
    "Used to open <code>.vcd</code>/<code>.fst</code> files when slang-server's " +
        "waveform viewer (Surfer, via WCP) isn't available. Leave empty to open with " +
        "Surfer when the WCP command runs <code>surfer</code> and it can be found, otherwise the " +
        "system's default program."

private const val DARKFIELD_LSP_COMMENT =
    "Leave empty to not use Darkfield (it is never looked up on PATH). When set, the " +
        "language server is started through darkfield-lsp, which wraps slang-server."

private const val DARKFIELD_UVM_SRC_COMMENT =
    "The <code>src</code> directory of uvm-core, passed to darkfield-lsp as <code>--uvm-src</code>. " +
        "Leave empty to not pass it. Ignored by Darkfield when the project root has a " +
        "<code>.darkfield.json</code>; has no effect while the darkfield-lsp path is empty."

private const val WAVEFORM_VIEWER_MODE_COMMENT =
    "Embedded viewing needs JCEF and the default <code>wcpCommand</code>. When either is " +
        "missing, the external viewer is used automatically. A change takes effect on Apply " +
        "(Apply restarts slang-server). Embedded viewing is not available on Windows, " +
        "or when darkfield-lsp is used."

/** The text shown for [mode] in the Waveform viewer combo; internal so the test can call it directly. */
internal fun waveformViewerModeDisplay(mode: RtlumeWaveformViewerMode): String = when (mode) {
    RtlumeWaveformViewerMode.EMBEDDED_WHEN_AVAILABLE -> "Embedded (when available)"
    RtlumeWaveformViewerMode.EXTERNAL -> "External"
}

/** Row comments are separate rows (see the comment in [RtlumeSettingsConfigurable.createPanel]), so the field's accessible description is set by hand. */
private fun plainAccessibleText(htmlComment: String): String = StringUtil.removeHtmlTags(htmlComment)

/**
 * Settings -> Languages & Frameworks -> RTLume (PLAN.md §4 M2 spec 1). For
 * slang-server, verible-verilog-format, and verible-verilog-lint, empty
 * means "use the copy bundled with this plugin, otherwise PATH" (PLAN.md §4
 * D10; see [dev.rtlume.lsp.RtlumeServerPathResolver]). iverilog/vvp/verilator/
 * yosys/dot (Graphviz)/bender/fusesoc/make/cocotb-config are never bundled, so empty means "resolve from PATH" for
 * those. The external waveform viewer field is different again: empty means
 * "open with Surfer when the WCP command runs `surfer` and it can be found, otherwise with the system's default
 * program" (see its own comment below). The
 * two Darkfield fields (PLAN.md M12) are opt-in: empty means "don't use
 * Darkfield" - they are never resolved from PATH and never bundled; the UVM
 * source directory is only passed to darkfield-lsp when set.
 */
class RtlumeSettingsConfigurable : BoundConfigurable("RTLume") {

    private val settings = RtlumeSettings.getInstance()

    /** Set by [createPanel]; used only by the Bender/FuseSoC [TestOnly] seams below. */
    private lateinit var benderField: Cell<TextFieldWithBrowseButton>
    private lateinit var fusesocField: Cell<TextFieldWithBrowseButton>
    private lateinit var waveformViewerModeCombo: Cell<ComboBox<RtlumeWaveformViewerMode>>

    override fun createPanel(): DialogPanel = panel {
        row("slang-server path:") {
            textFieldWithBrowseButton("Select slang-server Executable")
                .bindText(settings::slangServerPath)
                .comment("Leave empty to use the copy bundled with this plugin, otherwise PATH.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                .align(AlignX.FILL)
                .resizableColumn()
        }
        row("verible-verilog-format path:") {
            textFieldWithBrowseButton("Select verible-verilog-format Executable")
                .bindText(settings::veribleFormatPath)
                .comment("Leave empty to use the copy bundled with this plugin, otherwise PATH.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                .align(AlignX.FILL)
                .resizableColumn()
        }
        row("verible-verilog-lint path:") {
            textFieldWithBrowseButton("Select verible-verilog-lint Executable")
                .bindText(settings::veribleLintPath)
                .comment("Leave empty to use the copy bundled with this plugin, otherwise PATH.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                .align(AlignX.FILL)
                .resizableColumn()
        }
        row("iverilog path:") {
            textFieldWithBrowseButton("Select iverilog Executable")
                .bindText(settings::iverilogPath)
                .comment("Leave empty to resolve <code>iverilog</code> from PATH.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                .align(AlignX.FILL)
                .resizableColumn()
        }
        row("verilator path:") {
            textFieldWithBrowseButton("Select verilator Executable")
                .bindText(settings::verilatorPath)
                .comment("Leave empty to resolve <code>verilator</code> from PATH.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                .align(AlignX.FILL)
                .resizableColumn()
        }
        row("yosys path:") {
            textFieldWithBrowseButton("Select yosys Executable")
                .bindText(settings::yosysPath)
                .comment("Leave empty to resolve <code>yosys</code> from PATH.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                .align(AlignX.FILL)
                .resizableColumn()
        }
        row("dot path:") {
            textFieldWithBrowseButton("Select dot Executable")
                .bindText(settings::dotPath)
                .comment("Leave empty to resolve <code>dot</code> from PATH (Graphviz; used by Show Schematic and Show State Machines).", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                .align(AlignX.FILL)
                .resizableColumn()
        }
        row("make path:") {
            textFieldWithBrowseButton("Select make Executable")
                .bindText(settings::makePath)
                .comment("Leave empty to resolve <code>make</code> from PATH.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                .align(AlignX.FILL)
                .resizableColumn()
        }
        row("cocotb-config path:") {
            textFieldWithBrowseButton("Select cocotb-config Executable")
                .bindText(settings::cocotbConfigPath)
                .comment("Leave empty to resolve <code>cocotb-config</code> from PATH.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                .align(AlignX.FILL)
                .resizableColumn()
        }
        row("Bender path:") {
            benderField = textFieldWithBrowseButton("Select Bender Executable")
                .bindText(settings::benderPath)
                .comment("Leave empty to resolve <code>bender</code> from PATH.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                .align(AlignX.FILL)
                .resizableColumn()
        }
        row("FuseSoC path:") {
            fusesocField = textFieldWithBrowseButton("Select FuseSoC Executable")
                .bindText(settings::fusesocPath)
                .comment("Leave empty to resolve <code>fusesoc</code> from PATH.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                .align(AlignX.FILL)
                .resizableColumn()
        }
        row("vvp path:") {
            textFieldWithBrowseButton("Select vvp Executable")
                .bindText(settings::vvpPath)
                .comment("Leave empty to resolve <code>vvp</code> from PATH.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                .align(AlignX.FILL)
                .resizableColumn()
        }
        row("Waveform viewer:") {
            waveformViewerModeCombo = comboBox(
                RtlumeWaveformViewerMode.values().toList(),
                textListCellRenderer("") { if (it == null) "" else waveformViewerModeDisplay(it) },
            )
                .bindItem(
                    { settings.waveformViewerMode },
                    { if (it != null) settings.waveformViewerMode = it },
                )
                .accessibleDescription(plainAccessibleText(WAVEFORM_VIEWER_MODE_COMMENT))
        }
        // Separate comment row, same reason as the one below.
        row {
            comment(WAVEFORM_VIEWER_MODE_COMMENT, maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
        }
        row("External waveform viewer path:") {
            textFieldWithBrowseButton("Select External Waveform Viewer Executable")
                .bindText(settings::externalWaveformViewerPath)
                .accessibleDescription(plainAccessibleText(WAVEFORM_VIEWER_COMMENT))
                .align(AlignX.FILL)
                .resizableColumn()
        }
        // On a labelled row, .comment() widens the page to label column + comment (up to 70 columns
        // even with MAX_LINE_LENGTH_WORD_WRAP), so 900x700 scrolled horizontally (M19-B runIde). Keep
        // long comments as full-width rows. Any enabledIf/visibleIf on the field above goes here too.
        row {
            comment(WAVEFORM_VIEWER_COMMENT, maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
        }
        row("darkfield-lsp path:") {
            textFieldWithBrowseButton("Select darkfield-lsp Executable")
                .bindText(settings::darkfieldLspPath)
                .accessibleDescription(plainAccessibleText(DARKFIELD_LSP_COMMENT))
                .align(AlignX.FILL)
                .resizableColumn()
        }
        // Same as above: separate comment row; keep enabledIf/visibleIf in sync.
        row {
            comment(DARKFIELD_LSP_COMMENT, maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
        }
        row("Darkfield UVM source directory:") {
            textFieldWithBrowseButton(
                FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Select UVM Source Directory"),
            )
                .bindText(settings::darkfieldUvmSrcPath)
                .accessibleDescription(plainAccessibleText(DARKFIELD_UVM_SRC_COMMENT))
                .align(AlignX.FILL)
                .resizableColumn()
        }
        // Same as above.
        row {
            comment(DARKFIELD_UVM_SRC_COMMENT, maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
        }
    }

    /**
     * Applying settings must take effect without a full IDE restart (PLAN.md
     * §4 M2 spec 1: "按 Apply 時，對每個已開啟的專案呼叫
     * stopAndRestartClientsIfNeeded"), and a previously-shown "server not
     * found" notification must be eligible to fire again if the new path is
     * still bad (spec 2: "設定變更後重置").
     */
    override fun apply() {
        val oldVeribleLintPath = settings.veribleLintPath
        val oldVerilatorPath = settings.verilatorPath
        super.apply()
        val veribleLintPathChanged = settings.veribleLintPath != oldVeribleLintPath
        val verilatorPathChanged = settings.verilatorPath != oldVerilatorPath
        for (project in ProjectManager.getInstance().openProjects) {
            RtlumeLspNotificationState.getInstance(project).reset()
            LspClientManager.getInstance(project).stopAndRestartClientsIfNeeded(RtlumeLspIntegrationProvider::class.java)
            if (veribleLintPathChanged) {
                // Changing the executable path alone doesn't touch any
                // document, so already-open files wouldn't otherwise get
                // re-linted (or stop erroring on a now-fixed path) until the
                // next unrelated edit (M3c 第 1 輪冷讀 item 3, mirroring the
                // project settings page - RtlumeProjectSettingsConfigurable.kt's
                // veribleLintEnabled handling).
                DaemonCodeAnalyzer.getInstance(project).restart("RtlumeSettingsConfigurable.apply: veribleLintPath changed")
            }
            if (verilatorPathChanged) {
                // Same reason as veribleLintPath above (PLAN.md §4 M11 D1).
                DaemonCodeAnalyzer.getInstance(project).restart("RtlumeSettingsConfigurable.apply: verilatorPath changed")
            }
        }
    }

    /** [TestOnly] seam: sets the Bender and FuseSoC path fields the way the user would. [createComponent] must have already been called. */
    @TestOnly
    fun setBenderAndFusesocPathsForTest(
        bender: String = benderField.component.text,
        fusesoc: String = fusesocField.component.text,
    ) {
        benderField.component.text = bender
        fusesocField.component.text = fusesoc
    }

    /** [TestOnly] seam: the text currently shown in the Bender path field. */
    @TestOnly
    fun benderPathTextForTest(): String = benderField.component.text

    /** [TestOnly] seam: the text currently shown in the FuseSoC path field. */
    @TestOnly
    fun fusesocPathTextForTest(): String = fusesocField.component.text

    /** [TestOnly] seam: selects a mode in the Waveform viewer combo the way the user would. [createComponent] must have already been called. */
    @TestOnly
    fun setWaveformViewerModeForTest(mode: RtlumeWaveformViewerMode) {
        waveformViewerModeCombo.component.selectedItem = mode
    }

    /** [TestOnly] seam: the mode currently selected in the Waveform viewer combo. */
    @TestOnly
    fun waveformViewerModeForTest(): RtlumeWaveformViewerMode? =
        waveformViewerModeCombo.component.selectedItem as RtlumeWaveformViewerMode?
}
