package dev.rtlume.lsp

import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import dev.rtlume.settings.RtlumeSettings
import java.io.File

/**
 * Resolves the slang-server executable path (PLAN.md §4 M2 spec 1-2): the
 * configured [RtlumeSettings.slangServerPath] wins if set, otherwise PATH is
 * searched.
 *
 * [PathEnvironmentVariableUtil.findExecutableInPathOnAnyOS] reads PATH via
 * `EnvironmentUtil`, which on macOS shells out to the user's login shell to
 * pick up PATH entries a Dock-launched IDE process wouldn't otherwise see
 * (e.g. entries added by shell rc files) - exactly the "IDE launched from
 * the Dock" case called out in the M2 spec, so this doesn't need any
 * macOS-specific handling of its own.
 */
object RtlumeServerPathResolver {

    sealed class Resolution {
        data class Found(val path: String) : Resolution()

        /** [configuredPath] is empty when the failure came from a PATH lookup rather than an explicit setting. */
        data class NotFound(val configuredPath: String) : Resolution()
    }

    fun resolve(): Resolution {
        val configuredPath = RtlumeSettings.getInstance().slangServerPath
        if (configuredPath.isNotBlank()) {
            val file = File(configuredPath)
            return if (file.isFile && file.canExecute()) Resolution.Found(configuredPath) else Resolution.NotFound(configuredPath)
        }

        val found = PathEnvironmentVariableUtil.findExecutableInPathOnAnyOS(RtlumeLspIntegrationProvider.SLANG_SERVER_COMMAND)
        return if (found != null) Resolution.Found(found.path) else Resolution.NotFound("")
    }
}
