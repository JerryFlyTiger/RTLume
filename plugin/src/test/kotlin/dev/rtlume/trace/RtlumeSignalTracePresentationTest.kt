package dev.rtlume.trace

import junit.framework.TestCase
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

/** PLAN.md M15b: every branch of [RtlumeSignalTracePresentation.present], exact strings. */
class RtlumeSignalTracePresentationTest : TestCase() {

    private val d = RtlumeSignalTraceDirection.DRIVERS
    private val l = RtlumeSignalTraceDirection.LOADS
    private val locs = listOf(
        Location("file:///b.sv", Range(Position(3, 1), Position(3, 4))),
        Location("file:///a.sv", Range(Position(9, 0), Position(9, 2))),
        Location("file:///b.sv", Range(Position(3, 1), Position(3, 4))),
    )

    private fun paths(n: Int) = (1..n).map { "top.p$it" }

    private fun found(n: Int, locations: List<Location>, truncated: Boolean = false) =
        RtlumeSignalTraceResult.Found(paths(n), truncated, locations)

    private fun hint(r: RtlumeSignalTraceResult, dir: RtlumeSignalTraceDirection) =
        (RtlumeSignalTracePresentation.present(r, dir) as RtlumeSignalTraceOutcome.Hint).text

    private fun nav(r: RtlumeSignalTraceResult, dir: RtlumeSignalTraceDirection) =
        RtlumeSignalTracePresentation.present(r, dir) as RtlumeSignalTraceOutcome.Navigate

    fun testNoServer() {
        assertEquals("slang-server is not running.", hint(RtlumeSignalTraceResult.NoServer, d))
        assertEquals("slang-server is not running.", hint(RtlumeSignalTraceResult.NoServer, l))
    }

    fun testNoSignal() {
        val text = "No signal from the design under the caret (or slang-server has not loaded a design)."
        assertEquals(text, hint(RtlumeSignalTraceResult.NoSignal, d))
        assertEquals(text, hint(RtlumeSignalTraceResult.NoSignal, l))
    }

    fun testNavigateSinglePath() {
        assertEquals("Drivers of top.p1", nav(found(1, locs), d).title)
        assertEquals("Loads of top.p1", nav(found(1, locs), l).title)
    }

    fun testNavigateTwoPathsSingular() {
        assertEquals("Drivers of top.p1 and 1 other instance", nav(found(2, locs), d).title)
        assertEquals("Loads of top.p1 and 1 other instance", nav(found(2, locs), l).title)
    }

    fun testNavigateThreePathsPlural() {
        assertEquals("Drivers of top.p1 and 2 other instances", nav(found(3, locs), d).title)
        assertEquals("Loads of top.p1 and 2 other instances", nav(found(3, locs), l).title)
    }

    fun testNavigateTruncated() {
        val n = MAX_TRACE_PATHS + 5
        assertEquals("Drivers of top.p1 and 36 other instances (first 32 queried)", nav(found(n, locs, true), d).title)
        assertEquals("Loads of top.p1 and 36 other instances (first 32 queried)", nav(found(n, locs, true), l).title)
    }

    fun testNavigatePassesLocationsThrough() {
        assertEquals(locs, nav(found(2, locs), d).locations)
        assertEquals(locs, nav(found(1, locs), l).locations)
    }

    fun testEmptySinglePath() {
        assertEquals("No drivers found for top.p1.", hint(found(1, emptyList()), d))
        assertEquals("No loads found for top.p1.", hint(found(1, emptyList()), l))
    }

    fun testEmptyMultiplePaths() {
        assertEquals("No drivers found for top.p1 or 1 other instance.", hint(found(2, emptyList()), d))
        assertEquals("No loads found for top.p1 or 2 other instances.", hint(found(3, emptyList()), l))
    }

    fun testEmptyTruncated() {
        val n = MAX_TRACE_PATHS + 5
        assertEquals(
            "No drivers found for top.p1 or 36 other instances. Only the first 32 of 37 instances were queried.",
            hint(found(n, emptyList(), true), d),
        )
        assertEquals(
            "No loads found for top.p1 or 36 other instances. Only the first 32 of 37 instances were queried.",
            hint(found(n, emptyList(), true), l),
        )
    }

    fun testFoundWithoutPathsFallsBackToNoSignal() {
        val text = "No signal from the design under the caret (or slang-server has not loaded a design)."
        assertEquals(text, hint(RtlumeSignalTraceResult.Found(emptyList(), false, emptyList()), d))
        assertEquals(text, hint(RtlumeSignalTraceResult.Found(emptyList(), false, locs), l))
    }
}
