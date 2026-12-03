package dev.rtlume.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service

/**
 * Where the waveform viewer opens (PLAN.md §4 M32): in the IDE when the embedded
 * viewer can be used, or always in the external viewer.
 *
 * The default must stay the first constant: XmlSerializer loads a string it does not recognise
 * as the first constant, so reordering would change what an unreadable settings file means.
 */
enum class RtlumeWaveformViewerMode { EMBEDDED_WHEN_AVAILABLE, EXTERNAL }

/**
 * Application-level (PLAN.md §4 M2 spec 1: server path is machine-specific,
 * not something to check into a project) settings for the slang-server
 * integration.
 */
@Service(Service.Level.APP)
@State(name = "RtlumeSettings", storages = [Storage("rtlume.xml")])
class RtlumeSettings : PersistentStateComponent<RtlumeSettings.State> {

    class State {
        /** Empty means "use the copy bundled with this plugin, otherwise PATH" (PLAN.md §4 D10; see [dev.rtlume.lsp.RtlumeServerPathResolver]). */
        var slangServerPath: String = ""

        /** Empty means "use the copy bundled with this plugin, otherwise PATH" (PLAN.md §4 M3b spec 1, D10; see [dev.rtlume.format.RtlumeVeribleFormatPathResolver]). */
        var veribleFormatPath: String = ""

        /** Empty means "use the copy bundled with this plugin, otherwise PATH" (PLAN.md §4 M3c spec 1, D10; see [dev.rtlume.lint.RtlumeVeribleLintPathResolver]). */
        var veribleLintPath: String = ""

        /** Empty means "resolve from PATH" (PLAN.md §4 M5b spec 1; see [dev.rtlume.run.iverilog.RtlumeIverilogPathResolver]). */
        var iverilogPath: String = ""

        /** Empty means "resolve from PATH" (PLAN.md §4 M11 D1; see [dev.rtlume.lint.RtlumeVerilatorPathResolver]). */
        var verilatorPath: String = ""

        /** Empty means "resolve from PATH" (PLAN.md M20; see [dev.rtlume.run.yosys.RtlumeYosysPathResolver]). */
        var yosysPath: String = ""

        /** Empty means "resolve from PATH" (PLAN.md M23; see [dev.rtlume.schematic.RtlumeDotPathResolver]). */
        var dotPath: String = ""

        /** Empty means "resolve from PATH" (PLAN.md M22; see [dev.rtlume.run.cocotb.RtlumeMakePathResolver]). */
        var makePath: String = ""

        /** Empty means "resolve from PATH" (PLAN.md M22; see [dev.rtlume.run.cocotb.RtlumeCocotbConfigPathResolver]). */
        var cocotbConfigPath: String = ""

        /** Empty means "resolve from PATH" (PLAN.md §4 M18 G3; see [dev.rtlume.project.generator.RtlumeBenderPathResolver]). */
        var benderPath: String = ""

        /** Empty means "resolve from PATH" (PLAN.md §4 M18 G3; see [dev.rtlume.project.generator.RtlumeFusesocPathResolver]). */
        var fusesocPath: String = ""

        /** Empty means "resolve from PATH" (PLAN.md §4 M5b spec 1; see [dev.rtlume.run.iverilog.RtlumeVvpPathResolver]). */
        var vvpPath: String = ""

        /**
         * Empty means "no external waveform viewer configured" (PLAN.md §4
         * M5c spec 3): the fallback path opens the waveform file with Surfer
         * (when the WCP command runs `surfer` and it can be found) or else the system's default program instead. Unlike the other paths above,
         * this one is never resolved from PATH - it's the fallback used
         * precisely when a viewer can't be found any other way (see
         * [dev.rtlume.run.waveform.RtlumeWaveformOpener]).
         */
        var externalWaveformViewerPath: String = ""

        /**
         * Empty means "don't use Darkfield" (PLAN.md M12 D13): unlike the paths
         * above this is never resolved from PATH and never bundled. When set,
         * the LSP is started through darkfield-lsp, which wraps slang-server
         * (see [dev.rtlume.lsp.RtlumeDarkfieldPathResolver]).
         */
        var darkfieldLspPath: String = ""

        /**
         * The `src` directory of uvm-core, passed to darkfield-lsp as
         * `--uvm-src`. Empty means the flag is not passed. Darkfield ignores it
         * when the project root has a `.darkfield.json`. Has no effect while
         * [darkfieldLspPath] is empty.
         */
        var darkfieldUvmSrcPath: String = ""

        /**
         * [RtlumeWaveformViewerMode.EMBEDDED_WHEN_AVAILABLE] still falls back to the external viewer
         * when the embedded one cannot be used (see [dev.rtlume.run.waveform.embedded.EmbeddedEligibility]).
         */
        var waveformViewerMode: RtlumeWaveformViewerMode = RtlumeWaveformViewerMode.EMBEDDED_WHEN_AVAILABLE
    }

    private var state = State()

    override fun getState(): State = state

    override fun loadState(state: State) {
        this.state = state
    }

    var slangServerPath: String
        get() = state.slangServerPath
        set(value) {
            state.slangServerPath = value
        }

    var veribleFormatPath: String
        get() = state.veribleFormatPath
        set(value) {
            state.veribleFormatPath = value
        }

    var veribleLintPath: String
        get() = state.veribleLintPath
        set(value) {
            state.veribleLintPath = value
        }

    var iverilogPath: String
        get() = state.iverilogPath
        set(value) {
            state.iverilogPath = value
        }

    var verilatorPath: String
        get() = state.verilatorPath
        set(value) {
            state.verilatorPath = value
        }

    var yosysPath: String
        get() = state.yosysPath
        set(value) {
            state.yosysPath = value
        }

    var dotPath: String
        get() = state.dotPath
        set(value) {
            state.dotPath = value
        }

    var makePath: String
        get() = state.makePath
        set(value) {
            state.makePath = value
        }

    var cocotbConfigPath: String
        get() = state.cocotbConfigPath
        set(value) {
            state.cocotbConfigPath = value
        }

    var benderPath: String
        get() = state.benderPath
        set(value) {
            state.benderPath = value
        }

    var fusesocPath: String
        get() = state.fusesocPath
        set(value) {
            state.fusesocPath = value
        }

    var vvpPath: String
        get() = state.vvpPath
        set(value) {
            state.vvpPath = value
        }

    var externalWaveformViewerPath: String
        get() = state.externalWaveformViewerPath
        set(value) {
            state.externalWaveformViewerPath = value
        }

    var darkfieldLspPath: String
        get() = state.darkfieldLspPath
        set(value) {
            state.darkfieldLspPath = value
        }

    var darkfieldUvmSrcPath: String
        get() = state.darkfieldUvmSrcPath
        set(value) {
            state.darkfieldUvmSrcPath = value
        }

    var waveformViewerMode: RtlumeWaveformViewerMode
        get() = state.waveformViewerMode
        set(value) {
            state.waveformViewerMode = value
        }

    companion object {
        fun getInstance(): RtlumeSettings = service()
    }
}
