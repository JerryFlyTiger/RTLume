package dev.rtlume.run.iverilog

import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.settings.RtlumeSettings

/**
 * Resolves the iverilog executable path (PLAN.md §4 M5b spec 1): the
 * configured [RtlumeSettings.iverilogPath] wins if set, otherwise PATH is
 * searched - same shape as [dev.rtlume.format.RtlumeVeribleFormatPathResolver],
 * sharing its underlying [RtlumeExecutablePathResolver] lookup instead of
 * copying it.
 */
object RtlumeIverilogPathResolver {

    const val COMMAND = "iverilog"

    fun resolve(): RtlumeExecutablePathResolver.Resolution =
        RtlumeExecutablePathResolver.resolve(COMMAND, RtlumeSettings.getInstance().iverilogPath)
}

/** Resolves the vvp executable path (PLAN.md §4 M5b spec 1), mirroring [RtlumeIverilogPathResolver]. */
object RtlumeVvpPathResolver {

    const val COMMAND = "vvp"

    fun resolve(): RtlumeExecutablePathResolver.Resolution =
        RtlumeExecutablePathResolver.resolve(COMMAND, RtlumeSettings.getInstance().vvpPath)
}
