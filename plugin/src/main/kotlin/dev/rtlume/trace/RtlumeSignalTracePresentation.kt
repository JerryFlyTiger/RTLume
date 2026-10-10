package dev.rtlume.trace

import org.eclipse.lsp4j.Location

sealed interface RtlumeSignalTraceOutcome {
    data class Navigate(val locations: List<Location>, val title: String) : RtlumeSignalTraceOutcome

    /** Plain text; the caller escapes it for HTML. */
    data class Hint(val text: String) : RtlumeSignalTraceOutcome
}

/** PLAN.md M15b: [RtlumeSignalTraceResult] -> what the UI should do. Pure, no IDE state. */
object RtlumeSignalTracePresentation {

    private val noSignal: RtlumeSignalTraceOutcome =
        RtlumeSignalTraceOutcome.Hint("No signal from the design under the caret (or slang-server has not loaded a design).")

    fun present(result: RtlumeSignalTraceResult, direction: RtlumeSignalTraceDirection): RtlumeSignalTraceOutcome =
        when (result) {
            RtlumeSignalTraceResult.NoServer -> RtlumeSignalTraceOutcome.Hint("slang-server is not running.")
            RtlumeSignalTraceResult.NoSignal -> noSignal
            is RtlumeSignalTraceResult.Found -> presentFound(result, direction)
        }

    private fun presentFound(found: RtlumeSignalTraceResult.Found, direction: RtlumeSignalTraceDirection): RtlumeSignalTraceOutcome {
        if (found.paths.isEmpty()) return noSignal
        val noun = if (direction == RtlumeSignalTraceDirection.DRIVERS) "drivers" else "loads"
        val first = found.paths[0]
        val others = found.paths.size - 1
        val othersText = if (others == 1) "$others other instance" else "$others other instances"
        if (found.locations.isNotEmpty()) {
            val title = buildString {
                append(noun.replaceFirstChar { it.uppercase() }).append(" of ").append(first)
                if (others > 0) append(" and ").append(othersText)
                if (found.truncated) append(" (first $MAX_TRACE_PATHS queried)")
            }
            return RtlumeSignalTraceOutcome.Navigate(found.locations, title)
        }
        val text = buildString {
            append("No ").append(noun).append(" found for ").append(first)
            if (others > 0) append(" or ").append(othersText)
            append('.')
            if (found.truncated) append(" Only the first $MAX_TRACE_PATHS of ${found.paths.size} instances were queried.")
        }
        return RtlumeSignalTraceOutcome.Hint(text)
    }
}
