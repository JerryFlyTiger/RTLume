package dev.rtlume.lint

import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.settings.RtlumeSettings

/**
 * Resolves the verilator executable path (PLAN.md §4 M11 D1): the configured
 * [RtlumeSettings.verilatorPath] wins if set, otherwise PATH is searched -
 * same shape as [dev.rtlume.run.iverilog.RtlumeIverilogPathResolver].
 *
 * Does *not* pass `useBundled = true` (PLAN.md §4 D10): verilator is not
 * bundled with this plugin, so only the PATH/configured-path tiers apply.
 */
object RtlumeVerilatorPathResolver {

    const val COMMAND = "verilator"

    fun resolve(): RtlumeExecutablePathResolver.Resolution =
        RtlumeExecutablePathResolver.resolve(COMMAND, RtlumeSettings.getInstance().verilatorPath)
}
