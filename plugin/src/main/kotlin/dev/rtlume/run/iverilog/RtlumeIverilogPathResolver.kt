package dev.rtlume.run.iverilog

import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.settings.RtlumeSettings

/**
 * Resolves the iverilog executable path (PLAN.md §4 M5b spec 1): the
 * configured [RtlumeSettings.iverilogPath] wins if set, otherwise PATH is
 * searched - same shape as [dev.rtlume.format.RtlumeVeribleFormatPathResolver],
 * sharing its underlying [RtlumeExecutablePathResolver] lookup instead of
 * copying it.
 *
 * Does *not* pass `useBundled = true` (PLAN.md §4 D10): iverilog/vvp are
 * GPL-2.0, so this plugin must never bundle a copy of them - only the
 * PATH/configured-path tiers apply here.
 */
object RtlumeIverilogPathResolver {

    const val COMMAND = "iverilog"

    fun resolve(): RtlumeExecutablePathResolver.Resolution =
        RtlumeExecutablePathResolver.resolve(COMMAND, RtlumeSettings.getInstance().iverilogPath)
}

/**
 * Resolves the vvp executable path (PLAN.md §4 M5b spec 1), mirroring
 * [RtlumeIverilogPathResolver] - including never opting into the bundled
 * lookup tier, for the same GPL-2.0 licensing reason.
 */
object RtlumeVvpPathResolver {

    const val COMMAND = "vvp"

    fun resolve(): RtlumeExecutablePathResolver.Resolution =
        RtlumeExecutablePathResolver.resolve(COMMAND, RtlumeSettings.getInstance().vvpPath)
}
