package dev.rtlume.project.generator

import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.settings.RtlumeSettings

/**
 * Resolves the fusesoc executable path (PLAN.md §4 M18 G3): the configured
 * [RtlumeSettings.fusesocPath] wins if set, otherwise PATH is searched - same
 * shape as [dev.rtlume.lint.RtlumeVerilatorPathResolver].
 *
 * Does *not* pass `useBundled = true` (PLAN.md §4 D10): fusesoc is not bundled
 * with this plugin, so only the PATH/configured-path tiers apply.
 */
object RtlumeFusesocPathResolver {

    const val COMMAND = "fusesoc"

    /**
     * [configuredPath] defaults to the current setting; the generate task passes the snapshot the action took on the
     * EDT, because it resolves on a background thread.
     */
    fun resolve(configuredPath: String = RtlumeSettings.getInstance().fusesocPath): RtlumeExecutablePathResolver.Resolution =
        RtlumeExecutablePathResolver.resolve(COMMAND, configuredPath)
}
