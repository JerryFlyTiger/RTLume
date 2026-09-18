package dev.rtlume.exec

import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import java.io.File

/**
 * Resolves an external executable's path: an explicitly configured path wins
 * if set, otherwise PATH is searched (PLAN.md §4 M3b spec 1: "沿用
 * RtlumeServerPathResolver 的解析方式（抽成通用的，不複製一份）"). Generalized
 * out of [dev.rtlume.lsp.RtlumeServerPathResolver], which now delegates here,
 * so both slang-server and verible-verilog-format share one PATH-lookup
 * implementation instead of two copies.
 *
 * [PathEnvironmentVariableUtil.findExecutableInPathOnAnyOS] reads PATH via
 * `EnvironmentUtil`, which on macOS shells out to the user's login shell to
 * pick up PATH entries a Dock-launched IDE process wouldn't otherwise see.
 */
object RtlumeExecutablePathResolver {

    sealed class Resolution {
        data class Found(val path: String) : Resolution()

        /** [configuredPath] is empty when the failure came from a PATH lookup rather than an explicit setting. */
        data class NotFound(val configuredPath: String) : Resolution()
    }

    fun resolve(command: String, configuredPath: String): Resolution {
        if (configuredPath.isNotBlank()) {
            val file = File(configuredPath)
            return if (file.isFile && file.canExecute()) Resolution.Found(configuredPath) else Resolution.NotFound(configuredPath)
        }

        val found = PathEnvironmentVariableUtil.findExecutableInPathOnAnyOS(command)
        return if (found != null) Resolution.Found(found.path) else Resolution.NotFound("")
    }
}
