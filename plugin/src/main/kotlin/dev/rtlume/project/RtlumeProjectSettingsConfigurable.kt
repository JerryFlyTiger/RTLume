package dev.rtlume.project

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.layout.selected
import com.intellij.ui.layout.selectedValueIs
import dev.rtlume.lsp.RtlumeLspIntegrationProvider
import dev.rtlume.lsp.RtlumeLspNotificationState
import org.jetbrains.annotations.TestOnly

/**
 * Settings -> Languages & Frameworks -> RTLume -> Project (PLAN.md §4 M3a
 * spec 5): compilation source (build file / top file / neither), personal
 * defines, the lint toggles, and (PLAN.md §4 M18 G3) the build file
 * generator (None / Bender / FuseSoC) with its targets / core / target.
 */
class RtlumeProjectSettingsConfigurable(private val project: Project) : BoundConfigurable("Project") {

    private val settings = RtlumeProjectSettings.getInstance(project)

    /** Local mirror of [RtlumeProjectSettings.compilationSource] for the radio group; committed to [settings] in [apply]. */
    private var compilationSource: RtlumeCompilationSource = settings.compilationSource

    private var buildFilePath: String = RtlumeProjectPaths.toAbsolutePath(project, settings.buildFile)
    private var topFilePath: String = RtlumeProjectPaths.toAbsolutePath(project, settings.topFile)

    /** Raw multi-line text, validated in [apply] before being split into [RtlumeProjectSettings.defines]. */
    private var definesText: String = settings.defines.joinToString("\n")

    /** Always project-relative on disk (PLAN.md §4 M3b spec 2); shown to the user as an absolute path like buildFile/topFile. */
    private var formatFlagfilePath: String = RtlumeProjectPaths.toAbsolutePath(project, settings.formatFlagfile)

    /** PLAN.md §4 M3c spec 1: "project 設定新增 veribleLintEnabled（預設關閉）". */
    private var veribleLintEnabled: Boolean = settings.veribleLintEnabled

    /** PLAN.md §4 M11 D1: verilator lint, off by default. */
    private var verilatorLintEnabled: Boolean = settings.verilatorLintEnabled

    /** PLAN.md §4 M18 G3: which tool generates the build file. */
    private var filelistGenerator: RtlumeFilelistGenerator = settings.filelistGenerator

    /** Raw text, split on whitespace/commas in [apply] into [RtlumeProjectSettings.benderTargets]; shown joined by one space. */
    private var benderTargetsText: String = settings.benderTargets.joinToString(" ")
    private var fusesocCore: String = settings.fusesocCore
    private var fusesocTarget: String = settings.fusesocTarget

    /**
     * Set by [createPanel]; used only by [selectCompilationSourceForTest] -
     * tests can't drive the real radio-button click, so they flip the
     * underlying Swing selection directly (this still goes through
     * [javax.swing.ButtonGroup]'s normal exclusive-selection handling, since
     * [javax.swing.AbstractButton.setSelected] delegates to it).
     */
    private lateinit var noneRadio: Cell<JBRadioButton>
    private lateinit var buildFileRadio: Cell<JBRadioButton>
    private lateinit var topFileRadio: Cell<JBRadioButton>

    /** Set by [createPanel]; used only by [setBuildFilePathForTest] - see its KDoc. */
    private lateinit var buildFileField: Cell<TextFieldWithBrowseButton>

    /** Set by [createPanel]; used by [apply] (normalizing the shown text) and the generator [TestOnly] seams ([setFilelistGeneratorForTest] and the `...TextForTest` readers). */
    private lateinit var generatorCombo: Cell<ComboBox<RtlumeFilelistGenerator>>
    private lateinit var benderTargetsField: Cell<JBTextField>
    private lateinit var fusesocCoreField: Cell<JBTextField>
    private lateinit var fusesocTargetField: Cell<JBTextField>

    override fun createPanel() = panel {
        // No ButtonsGroup.bind(::compilationSource): that inline extension
        // pulls in bytecode built against a newer JVM target than this
        // project compiles for (JDK 21) and fails to compile. Each radio
        // button is bound individually via bindSelected instead - equivalent
        // behavior (mutually exclusive by virtue of the shared buttonsGroup),
        // just without the single group-level property binding.
        buttonsGroup {
            row {
                noneRadio = radioButton("None")
                    .bindSelected({ compilationSource == RtlumeCompilationSource.NONE }, { if (it) compilationSource = RtlumeCompilationSource.NONE })
                    .comment("Shallow analysis only - no cross-file elaboration.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
            }
            row {
                buildFileRadio = radioButton("Build file (.f)")
                    .bindSelected(
                        { compilationSource == RtlumeCompilationSource.BUILD_FILE },
                        { if (it) compilationSource = RtlumeCompilationSource.BUILD_FILE },
                    )
            }
            indent {
                row("Build file:") {
                    buildFileField = textFieldWithBrowseButton(
                        FileChooserDescriptorFactory.createSingleFileDescriptor("f").withTitle("Select Build File"),
                        project,
                    ) { it.path }
                        .bindText(::buildFilePath)
                        .align(AlignX.FILL)
                        .resizableColumn()
                }
            }.enabledIf(buildFileRadio.component.selected)
            row {
                topFileRadio = radioButton("Top file")
                    .bindSelected(
                        { compilationSource == RtlumeCompilationSource.TOP_FILE },
                        { if (it) compilationSource = RtlumeCompilationSource.TOP_FILE },
                    )
                    .comment("slang-server elaborates from this file and follows its own dependencies - no .f needed.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
            }
            indent {
                row("Top file:") {
                    textFieldWithBrowseButton(
                        FileChooserDescriptorFactory.singleFile()
                            .withExtensionFilter("SystemVerilog/Verilog", "sv", "svh", "v", "vh"),
                        project,
                    ) { it.path }
                        .bindText(::topFilePath)
                        .align(AlignX.FILL)
                        .resizableColumn()
                }
            }.enabledIf(topFileRadio.component.selected)
        }

        row {
            comment(
                "Files that reference each other's `define`s or \$unit-scope names must all be listed in the " +
                    "build file - files left out still get shallow (no-build-file) analysis, regardless of " +
                    "--single-unit (PLAN.md §4 M3a spec 6 real-server test: --single-unit made no observable " +
                    "difference once the files were already listed).",
                maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
            )
        }

        row("Personal defines:") {
            textArea()
                .bindText(::definesText)
                .align(AlignX.FILL)
                .resizableColumn()
                .comment("One per line: NAME or NAME=VALUE. Written only to .slang/local/server.json.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
        }

        row("Format flagfile:") {
            textFieldWithBrowseButton(
                FileChooserDescriptorFactory.singleFile().withTitle("Select verible-verilog-format Flagfile"),
                project,
            ) { it.path }
                .bindText(::formatFlagfilePath)
                .comment("Optional verible-verilog-format --flagfile, e.g. for --indentation_spaces or --column_limit.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                .align(AlignX.FILL)
                .resizableColumn()
        }

        row {
            checkBox("Lint with verible-verilog-lint")
                .bindSelected(::veribleLintEnabled)
                .comment(
                    "Runs on every highlighting pass, not just on save. Reads " +
                        "<code>.rules.verible_lint</code> from the project root if present. " +
                        "<code>.vh</code>/<code>.svh</code> headers are never linted standalone.",
                    maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                )
        }

        row {
            checkBox("Lint with verilator")
                .bindSelected(::verilatorLintEnabled)
                .comment(
                    "Runs <code>verilator --lint-only</code> on the saved files. " +
                        "Requires build file (.f) mode: set the compilation source above to a build file.",
                    maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                )
        }

        group("Build file generator") {
            row("Generator:") {
                generatorCombo = comboBox(
                    RtlumeFilelistGenerator.values().toList(),
                    textListCellRenderer("") {
                        when (it) {
                            RtlumeFilelistGenerator.NONE -> "None"
                            RtlumeFilelistGenerator.BENDER -> "Bender"
                            RtlumeFilelistGenerator.FUSESOC -> "FuseSoC"
                            null -> ""
                        }
                    },
                ).bindItem({ filelistGenerator }, { if (it != null) filelistGenerator = it })
            }
            row("Bender targets:") {
                benderTargetsField = textField()
                    .bindText(::benderTargetsText)
                    .align(AlignX.FILL)
                    .resizableColumn()
            }.enabledIf(generatorCombo.component.selectedValueIs(RtlumeFilelistGenerator.BENDER))
            row("FuseSoC core (VLNV):") {
                fusesocCoreField = textField()
                    .bindText(::fusesocCore)
                    .align(AlignX.FILL)
                    .resizableColumn()
            }.enabledIf(generatorCombo.component.selectedValueIs(RtlumeFilelistGenerator.FUSESOC))
            row("FuseSoC target:") {
                fusesocTargetField = textField()
                    .bindText(::fusesocTarget)
                    .comment("Empty uses the core's default target.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                    .align(AlignX.FILL)
                    .resizableColumn()
            }.enabledIf(generatorCombo.component.selectedValueIs(RtlumeFilelistGenerator.FUSESOC))
            row {
                comment(
                    "Run Tools | Generate Build File to write .slang/local/builds/rtlume-bender.f or " +
                        "rtlume-fusesoc.f and use it as the build file.",
                    maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                )
            }
        }
    }

    override fun apply() {
        // Populates compilationSource/buildFilePath/topFilePath/definesText
        // from the live UI components (bindSelected/bindText) - must run
        // before reading them below. Does not touch `settings`.
        super.apply()

        val invalidLine = definesLines().firstOrNull { !isValidDefine(it) }
        if (invalidLine != null) {
            throw ConfigurationException("Invalid define \"$invalidLine\": expected NAME or NAME=VALUE with no whitespace in VALUE.")
        }

        // A previously-shown "compilation source file missing" notification
        // must be eligible to fire again after Apply (item 3, mirroring the
        // app settings page - RtlumeSettingsConfigurable.apply - PLAN.md §4
        // M3a spec 2: "設定變更後重置").
        RtlumeLspNotificationState.getInstance(project).reset()

        // Compares the mode *and* the effective (stored) path of whichever
        // mode is active (第 1 輪冷讀 item 2): comparing the enum alone
        // missed "same mode, different path" - e.g. picking a different
        // build file while staying on BUILD_FILE never re-sent the command,
        // leaving slang-server pointed at the old file.
        val newBuildFile = RtlumeProjectPaths.toStoredPath(project, buildFilePath)
        val newTopFile = RtlumeProjectPaths.toStoredPath(project, topFilePath)
        val sourceChanged = compilationSource != settings.compilationSource ||
            when (compilationSource) {
                RtlumeCompilationSource.NONE -> false
                RtlumeCompilationSource.BUILD_FILE -> newBuildFile != settings.buildFile
                RtlumeCompilationSource.TOP_FILE -> newTopFile != settings.topFile
            }
        val definesChanged = definesLines() != settings.defines
        val lintEnabledChanged = veribleLintEnabled != settings.veribleLintEnabled
        val verilatorLintEnabledChanged = verilatorLintEnabled != settings.verilatorLintEnabled

        settings.compilationSource = compilationSource
        settings.buildFile = newBuildFile
        settings.topFile = newTopFile
        settings.defines = definesLines()
        settings.formatFlagfile = RtlumeProjectPaths.toStoredPath(project, formatFlagfilePath)
        settings.veribleLintEnabled = veribleLintEnabled
        settings.verilatorLintEnabled = verilatorLintEnabled

        // Not part of sourceChanged: these four only configure the generator
        // (PLAN.md §4 M18 G3), they don't change what slang-server is given.
        settings.filelistGenerator = filelistGenerator
        settings.benderTargets = benderTargetsList()
        settings.fusesocCore = fusesocCore.trim()
        settings.fusesocTarget = fusesocTarget.trim()
        // Show the stored (normalized) form so isModified() is false and
        // reset() agrees with what is shown.
        benderTargetsText = settings.benderTargets.joinToString(" ")
        fusesocCore = settings.fusesocCore
        fusesocTarget = settings.fusesocTarget
        benderTargetsField.component.text = benderTargetsText
        fusesocCoreField.component.text = fusesocCore
        fusesocTargetField.component.text = fusesocTarget

        if (definesChanged) {
            RtlumePersonalDefinesWriter.write(project)
        }
        // Verilator lint runs against the compilation source (build file) and
        // defines, so with it enabled those changes alter its output too.
        if (lintEnabledChanged || verilatorLintEnabledChanged ||
            (verilatorLintEnabled && (sourceChanged || definesChanged))
        ) {
            // Toggling the setting alone doesn't touch any document, so the
            // daemon wouldn't otherwise re-run collectInformation() on
            // already-open files until the next unrelated edit.
            DaemonCodeAnalyzer.getInstance(project).restart("RtlumeProjectSettingsConfigurable.apply: veribleLintEnabled/verilatorLintEnabled changed")
        }
        if (sourceChanged) {
            val clients = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)
            ApplicationManager.getApplication().executeOnPooledThread {
                for (client in clients) {
                    try {
                        RtlumeCompilationSourceSync.onApply(project, client)
                    } catch (e: ProcessCanceledException) {
                        throw e
                    } catch (e: Exception) {
                        thisLogger().warn("RtlumeCompilationSourceSync.onApply failed", e)
                    }
                }
            }
        }
    }

    /**
     * [TestOnly] seam: selects [source]'s radio button the way a real click
     * would (through [javax.swing.ButtonGroup]'s exclusive selection), since
     * tests can't dispatch an actual Swing click. [createComponent] must have
     * already been called.
     */
    @TestOnly
    fun selectCompilationSourceForTest(source: RtlumeCompilationSource) {
        when (source) {
            RtlumeCompilationSource.NONE -> noneRadio.component.isSelected = true
            RtlumeCompilationSource.BUILD_FILE -> buildFileRadio.component.isSelected = true
            RtlumeCompilationSource.TOP_FILE -> topFileRadio.component.isSelected = true
        }
    }

    /**
     * [TestOnly] seam: sets the build file text field the way typing into it
     * (or picking a file from the browse dialog) would, since tests can't
     * dispatch real keystrokes. [createComponent] must have already been
     * called.
     */
    @TestOnly
    fun setBuildFilePathForTest(path: String) {
        buildFileField.component.text = path
    }

    /**
     * [TestOnly] seam: sets the four Build file generator controls the way
     * the user would. [createComponent] must have already been called.
     */
    @TestOnly
    fun setFilelistGeneratorForTest(
        generator: RtlumeFilelistGenerator,
        benderTargets: String = benderTargetsField.component.text,
        fusesocCore: String = fusesocCoreField.component.text,
        fusesocTarget: String = fusesocTargetField.component.text,
    ) {
        generatorCombo.component.selectedItem = generator
        benderTargetsField.component.text = benderTargets
        fusesocCoreField.component.text = fusesocCore
        fusesocTargetField.component.text = fusesocTarget
    }

    /** [TestOnly] seam: the text currently shown in the Bender targets field. */
    @TestOnly
    fun benderTargetsTextForTest(): String = benderTargetsField.component.text

    /** [TestOnly] seam: the text currently shown in the FuseSoC core field. */
    @TestOnly
    fun fusesocCoreTextForTest(): String = fusesocCoreField.component.text

    /** [TestOnly] seam: the text currently shown in the FuseSoC target field. */
    @TestOnly
    fun fusesocTargetTextForTest(): String = fusesocTargetField.component.text

    /** [TestOnly] seam: the generator currently selected in the combo box. */
    @TestOnly
    fun selectedGeneratorForTest(): RtlumeFilelistGenerator? = generatorCombo.component.selectedItem as RtlumeFilelistGenerator?

    /** [TestOnly] seam: `isEnabled` of (Bender targets, FuseSoC core, FuseSoC target), driven by `enabledIf`. */
    @TestOnly
    fun generatorFieldsEnabledForTest(): Triple<Boolean, Boolean, Boolean> = Triple(
        benderTargetsField.component.isEnabled,
        fusesocCoreField.component.isEnabled,
        fusesocTargetField.component.isEnabled,
    )

    // isModified(): BoundConfigurable's default (from the panel's own bound
    // properties - compilationSource/buildFilePath/topFilePath/definesText/
    // formatFlagfilePath/the two lint flags and the four generator fields)
    // is sufficient; no need to compare against `settings` directly.

    private fun benderTargetsList(): List<String> = benderTargetsText.split(Regex("[\\s,\uFF0C\u3000\u3001\u00A0]+")).filter { it.isNotEmpty() }

    private fun definesLines(): List<String> = definesText.lines().map { it.trim() }.filter { it.isNotEmpty() }
}
