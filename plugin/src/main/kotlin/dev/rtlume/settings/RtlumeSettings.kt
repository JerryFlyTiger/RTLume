package dev.rtlume.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service

/**
 * Application-level (PLAN.md §4 M2 spec 1: server path is machine-specific,
 * not something to check into a project) settings for the slang-server
 * integration.
 */
@Service(Service.Level.APP)
@State(name = "RtlumeSettings", storages = [Storage("rtlume.xml")])
class RtlumeSettings : PersistentStateComponent<RtlumeSettings.State> {

    class State {
        /** Empty means "resolve from PATH" (see [dev.rtlume.lsp.RtlumeServerPathResolver]). */
        var slangServerPath: String = ""

        /** Empty means "resolve from PATH" (PLAN.md §4 M3b spec 1; see [dev.rtlume.format.RtlumeVeribleFormatPathResolver]). */
        var veribleFormatPath: String = ""

        /** Empty means "resolve from PATH" (PLAN.md §4 M3c spec 1; see [dev.rtlume.lint.RtlumeVeribleLintPathResolver]). */
        var veribleLintPath: String = ""

        /** Empty means "resolve from PATH" (PLAN.md §4 M5b spec 1; see [dev.rtlume.run.iverilog.RtlumeIverilogPathResolver]). */
        var iverilogPath: String = ""

        /** Empty means "resolve from PATH" (PLAN.md §4 M5b spec 1; see [dev.rtlume.run.iverilog.RtlumeVvpPathResolver]). */
        var vvpPath: String = ""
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

    var vvpPath: String
        get() = state.vvpPath
        set(value) {
            state.vvpPath = value
        }

    companion object {
        fun getInstance(): RtlumeSettings = service()
    }
}
