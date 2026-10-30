package dev.rtlume.run.yosys

import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.settings.RtlumeSettings

/**
 * Resolves the yosys executable path (PLAN.md M20): the configured
 * [RtlumeSettings.yosysPath] wins if set, otherwise PATH is searched -
 * same shape as [dev.rtlume.lint.RtlumeVerilatorPathResolver].
 *
 * Does *not* pass `useBundled = true` (PLAN.md §4 D10): yosys is not
 * bundled with this plugin, so only the PATH/configured-path tiers apply.
 */
object RtlumeYosysPathResolver {

    const val COMMAND = "yosys"

    fun resolve(): RtlumeExecutablePathResolver.Resolution =
        RtlumeExecutablePathResolver.resolve(COMMAND, RtlumeSettings.getInstance().yosysPath)
}
