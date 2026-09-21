package dev.rtlume.format

import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.settings.RtlumeSettings

/**
 * Resolves the verible-verilog-format executable path (PLAN.md §4 M3b spec
 * 1, D10): the configured [RtlumeSettings.veribleFormatPath] wins if set,
 * otherwise the copy bundled with this plugin wins, otherwise PATH is
 * searched - same shape as [dev.rtlume.lsp.RtlumeServerPathResolver],
 * sharing its underlying [RtlumeExecutablePathResolver] lookup instead of
 * copying it.
 */
object RtlumeVeribleFormatPathResolver {

    const val COMMAND = "verible-verilog-format"

    fun resolve(): RtlumeExecutablePathResolver.Resolution =
        RtlumeExecutablePathResolver.resolve(COMMAND, RtlumeSettings.getInstance().veribleFormatPath, useBundled = true)
}
