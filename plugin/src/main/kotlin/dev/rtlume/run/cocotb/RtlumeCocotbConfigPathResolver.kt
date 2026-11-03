package dev.rtlume.run.cocotb

import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.settings.RtlumeSettings

/**
 * Resolves the cocotb-config executable path (PLAN.md M22): the configured
 * [RtlumeSettings.cocotbConfigPath] wins if set, otherwise PATH is searched -
 * same shape as [dev.rtlume.run.yosys.RtlumeYosysPathResolver].
 *
 * Does *not* pass `useBundled = true` (PLAN.md §4 D10): cocotb-config is not
 * bundled with this plugin, so only the PATH/configured-path tiers apply.
 */
object RtlumeCocotbConfigPathResolver {

    const val COMMAND = "cocotb-config"

    fun resolve(): RtlumeExecutablePathResolver.Resolution =
        RtlumeExecutablePathResolver.resolve(COMMAND, RtlumeSettings.getInstance().cocotbConfigPath)
}
