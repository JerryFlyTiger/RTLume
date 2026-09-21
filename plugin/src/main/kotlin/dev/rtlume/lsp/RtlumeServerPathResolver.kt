package dev.rtlume.lsp

import dev.rtlume.exec.RtlumeExecutablePathResolver
import dev.rtlume.settings.RtlumeSettings

/**
 * Resolves the slang-server executable path (PLAN.md §4 M2 spec 1-2, D10):
 * the configured [RtlumeSettings.slangServerPath] wins if set, otherwise the
 * copy bundled with this plugin wins, otherwise PATH is searched. Delegates
 * the actual lookup to [RtlumeExecutablePathResolver] (PLAN.md §4 M3b spec
 * 1), which verible-verilog-format's own resolver
 * ([dev.rtlume.format.RtlumeVeribleFormatPathResolver]) also uses - this
 * class keeps its own [Resolution] type (rather than switching callers over
 * to the generic one) so none of the existing call sites/tests need to
 * change shape.
 */
object RtlumeServerPathResolver {

    sealed class Resolution {
        data class Found(val path: String) : Resolution()

        /** [configuredPath] is empty when the failure came from a bundled/PATH lookup rather than an explicit setting. */
        data class NotFound(val configuredPath: String) : Resolution()
    }

    fun resolve(): Resolution =
        when (
            val resolution = RtlumeExecutablePathResolver.resolve(
                RtlumeLspIntegrationProvider.SLANG_SERVER_COMMAND,
                RtlumeSettings.getInstance().slangServerPath,
                useBundled = true,
            )
        ) {
            is RtlumeExecutablePathResolver.Resolution.Found -> Resolution.Found(resolution.path)
            is RtlumeExecutablePathResolver.Resolution.NotFound -> Resolution.NotFound(resolution.configuredPath)
        }
}
