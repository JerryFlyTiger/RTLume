package dev.rtlume.exec

import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.openapi.application.PathManager
import java.io.File

/**
 * Resolves an external executable's path: an explicitly configured path wins
 * if set, otherwise - for callers that opt in via [useBundled] (PLAN.md §4
 * D10, M7d) - the copy bundled with this plugin's own install directory
 * wins, otherwise PATH is searched (PLAN.md §4 M3b spec 1: "沿用
 * RtlumeServerPathResolver 的解析方式（抽成通用的，不複製一份）"). Generalized
 * out of [dev.rtlume.lsp.RtlumeServerPathResolver], which now delegates here,
 * so both slang-server and verible-verilog-format share one lookup
 * implementation instead of two copies.
 *
 * [PathEnvironmentVariableUtil.findExecutableInPathOnAnyOS] reads PATH via
 * `EnvironmentUtil`, which on macOS shells out to the user's login shell to
 * pick up PATH entries a Dock-launched IDE process wouldn't otherwise see.
 */
object RtlumeExecutablePathResolver {

    /**
     * Overridable for tests, which don't run from a real installed plugin
     * layout and need to point at a fake bundled `bin/` dir instead. Tests
     * save the original provider in `setUp` and restore that saved reference
     * in `tearDown`, rather than reconstructing a new lambda.
     *
     * Derived from this class's own jar location rather than a
     * [com.intellij.ide.plugins.PluginManager]/`PluginManagerCore` lookup by
     * ID or by class: every such overload tried here is annotated
     * `@ApiStatus.Internal` and fails `dev/gate.sh`'s `verifyPlugin` step.
     * [PathManager.getJarPathForClass] is the stable, non-internal API for
     * "where is the code that's running right now" - a plugin's installed
     * layout is `<pluginPath>/lib/` (containing this plugin's jars), so the
     * jar's grandparent directory is `<pluginPath>`.
     */
    internal var bundledDirProvider: () -> File? = {
        PathManager.getJarPathForClass(RtlumeExecutablePathResolver::class.java)?.let { jarPath ->
            File(jarPath).parentFile // lib/
                ?.parentFile // <pluginPath>
                ?.let { pluginPath -> File(pluginPath, "bin") }
        }
    }

    sealed class Resolution {
        data class Found(val path: String) : Resolution()

        /** [configuredPath] is empty when the failure came from a bundled/PATH lookup rather than an explicit setting. */
        data class NotFound(val configuredPath: String) : Resolution()
    }

    /**
     * @param useBundled opts into the bundled lookup tier (PLAN.md §4 D10:
     * "只有 slang-server、verible-verilog-format、verible-verilog-lint 走隨附
     * 層"). Defaults to `false` so a new caller doesn't silently pick up a
     * bundled executable it never asked for; iverilog/vvp (GPL-2.0 licensing)
     * and the waveform viewer must never pass `true`.
     */
    fun resolve(command: String, configuredPath: String, useBundled: Boolean = false): Resolution {
        if (configuredPath.isNotBlank()) {
            val file = File(configuredPath)
            return if (file.isFile && file.canExecute()) Resolution.Found(configuredPath) else Resolution.NotFound(configuredPath)
        }

        if (useBundled) {
            val bundled = findBundled(command)
            if (bundled != null) return Resolution.Found(bundled.absolutePath)
        }

        val found = PathEnvironmentVariableUtil.findExecutableInPathOnAnyOS(command)
        return if (found != null) Resolution.Found(found.path) else Resolution.NotFound("")
    }

    private fun findBundled(command: String): File? {
        val dir = bundledDirProvider() ?: return null
        // On Windows this would need the executable extension appended (as
        // PathEnvironmentVariableUtil does for its own PATH search), since a
        // bare `command` won't match e.g. `slang-server.exe`. Deferred to
        // PLAN.md M7g along with the rest of Windows support.
        val file = File(dir, command)
        return if (file.isFile && file.canExecute()) file else null
    }
}
