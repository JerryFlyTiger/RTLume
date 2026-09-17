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

    companion object {
        fun getInstance(): RtlumeSettings = service()
    }
}
