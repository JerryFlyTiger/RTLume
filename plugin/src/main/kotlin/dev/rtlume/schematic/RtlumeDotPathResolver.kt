package dev.rtlume.schematic

import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.settings.RtlumeSettings

/**
 * Resolves the Graphviz `dot` executable path (PLAN.md M23): the configured
 * [RtlumeSettings.dotPath] wins if set, otherwise PATH is searched -
 * same shape as [dev.rtlume.run.yosys.RtlumeYosysPathResolver].
 *
 * Does *not* pass `useBundled = true` (PLAN.md §4 D10): dot is not
 * bundled with this plugin, so only the PATH/configured-path tiers apply.
 */
object RtlumeDotPathResolver {

    const val COMMAND = "dot"

    fun resolve(): RtlumeExecutablePathResolver.Resolution =
        RtlumeExecutablePathResolver.resolve(COMMAND, RtlumeSettings.getInstance().dotPath)
}
