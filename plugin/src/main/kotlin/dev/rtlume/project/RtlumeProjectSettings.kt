package dev.rtlume.project

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project

/**
 * Which compilation source (if any) drives slang-server's elaborated view of
 * this project (PLAN.md §4 M3「決定」): "top module" became "top file"
 * because `slang.setTopLevel` takes a file, not a module name (PLAN.md §4
 * M3 開工前偵察).
 */
enum class RtlumeCompilationSource { NONE, BUILD_FILE, TOP_FILE }

/**
 * Project-level RTLume settings (PLAN.md §4 M3a spec 1): compilation source
 * (build file / top file / neither), and personal defines. Stored in
 * `.idea/workspace.xml` (PLAN.md §4 M3「決定」: this is personal, machine-local
 * config - team-shared config belongs in the user's own `.slang/server.json`,
 * which RTLume never writes to - see [RtlumePersonalDefinesWriter]).
 */
@Service(Service.Level.PROJECT)
@State(name = "RtlumeProjectSettings", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class RtlumeProjectSettings : PersistentStateComponent<RtlumeProjectSettings.State> {

    class State {
        var compilationSource: RtlumeCompilationSource = RtlumeCompilationSource.NONE

        /**
         * Stored relative to the project root if the path is inside it,
         * absolute otherwise ([RtlumeProjectPaths]). Both fields keep their
         * value when [compilationSource] is switched away and back (PLAN.md
         * §4 M3a spec 1: "切換模式時保留另一個欄位的值，切回來不用重選").
         */
        var buildFile: String = ""
        var topFile: String = ""

        /** Each entry is `NAME` or `NAME=VALUE` (PLAN.md §4 M3a spec 1/3). */
        var defines: MutableList<String> = mutableListOf()

        /**
         * The `-D` tokens this plugin itself last wrote into
         * `.slang/local/server.json`'s `flags` string (PLAN.md §4 M3a spec
         * 3), so the next write removes exactly those tokens without
         * disturbing flags the user wrote by hand.
         */
        var writtenDefineFlags: MutableList<String> = mutableListOf()

        /**
         * Optional verible-verilog-format `--flagfile` (PLAN.md §4 M3b spec
         * 2), stored relative to the project root (spec: "選填，專案相對路徑") -
         * unlike [buildFile]/[topFile] this one is always project-relative,
         * never absolute. Empty means no `--flagfile` argument is added.
         */
        var formatFlagfile: String = ""

        /** Optional verible lint (PLAN.md §4 M3c spec 1), off by default: "project 設定新增 veribleLintEnabled（預設關閉）". */
        var veribleLintEnabled: Boolean = false

        /** Optional verilator lint (PLAN.md §4 M11 D1), off by default; only runs in build-file (.f) mode (D2). */
        var verilatorLintEnabled: Boolean = false
    }

    private var state = State()

    override fun getState(): State = state

    override fun loadState(state: State) {
        this.state = state
    }

    var compilationSource: RtlumeCompilationSource
        get() = state.compilationSource
        set(value) {
            state.compilationSource = value
        }

    var buildFile: String
        get() = state.buildFile
        set(value) {
            state.buildFile = value
        }

    var topFile: String
        get() = state.topFile
        set(value) {
            state.topFile = value
        }

    var defines: List<String>
        get() = state.defines
        set(value) {
            state.defines = value.toMutableList()
        }

    var writtenDefineFlags: List<String>
        get() = state.writtenDefineFlags
        set(value) {
            state.writtenDefineFlags = value.toMutableList()
        }

    var formatFlagfile: String
        get() = state.formatFlagfile
        set(value) {
            state.formatFlagfile = value
        }

    var veribleLintEnabled: Boolean
        get() = state.veribleLintEnabled
        set(value) {
            state.veribleLintEnabled = value
        }

    var verilatorLintEnabled: Boolean
        get() = state.verilatorLintEnabled
        set(value) {
            state.verilatorLintEnabled = value
        }

    companion object {
        fun getInstance(project: Project): RtlumeProjectSettings = project.service()
    }
}
