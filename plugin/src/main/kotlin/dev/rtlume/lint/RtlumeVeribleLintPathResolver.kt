package dev.rtlume.lint

import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.settings.RtlumeSettings

/**
 * Resolves the verible-verilog-lint executable path (PLAN.md §4 M3c spec 1,
 * D10): the configured [RtlumeSettings.veribleLintPath] wins if set,
 * otherwise the copy bundled with this plugin wins, otherwise PATH is
 * searched - same shape as [dev.rtlume.format.RtlumeVeribleFormatPathResolver].
 */
object RtlumeVeribleLintPathResolver {

    const val COMMAND = "verible-verilog-lint"

    fun resolve(): RtlumeExecutablePathResolver.Resolution =
        RtlumeExecutablePathResolver.resolve(COMMAND, RtlumeSettings.getInstance().veribleLintPath, useBundled = true)
}
