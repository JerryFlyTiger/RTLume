package dev.rtlume.schematic.view

import junit.framework.TestCase

/** PLAN.md M23-D1: zoom arithmetic. */
class DiagramZoomTest : TestCase() {

    fun testStepDoubleMatchesIntAndFractionIsBetween() {
        assertEquals(DiagramZoom.step(1.0, 1), DiagramZoom.step(1.0, 1.0), 0.0)
        assertEquals(DiagramZoom.step(1.0, -2), DiagramZoom.step(1.0, -2.0), 0.0)
        val half = DiagramZoom.step(1.0, 0.5)
        assertTrue(half < 1.0 && half > DiagramZoom.step(1.0, 1))
    }

    fun testClamp() {
        assertEquals(0.1, DiagramZoom.clamp(0.0), 0.0)
        assertEquals(0.1, DiagramZoom.clamp(-3.0), 0.0)
        assertEquals(0.1, DiagramZoom.clamp(0.1), 0.0)
        assertEquals(1.0, DiagramZoom.clamp(1.0), 0.0)
        assertEquals(4.0, DiagramZoom.clamp(4.0), 0.0)
        assertEquals(4.0, DiagramZoom.clamp(9.0), 0.0)
        assertEquals(1.0, DiagramZoom.clamp(Double.NaN), 0.0)
    }

    fun testStepDirectionAndSize() {
        assertEquals(1.1, DiagramZoom.step(1.0, -1), 1e-12)
        assertEquals(1.0 / 1.1, DiagramZoom.step(1.0, 1), 1e-12)
        assertEquals(1.21, DiagramZoom.step(1.0, -2), 1e-12)
        assertEquals(1.0, DiagramZoom.step(1.0, 0), 0.0)
    }

    fun testStepClamps() {
        assertEquals(4.0, DiagramZoom.step(3.9, -5), 0.0)
        assertEquals(0.1, DiagramZoom.step(0.11, 5), 0.0)
        assertEquals(4.0, DiagramZoom.step(4.0, -1), 0.0)
        assertEquals(0.1, DiagramZoom.step(0.1, 1), 0.0)
    }

    fun testFitShrinksToTheTighterAxis() {
        assertEquals(0.5, DiagramZoom.fit(1000.0, 400.0, 500, 500), 1e-12)
        assertEquals(0.25, DiagramZoom.fit(400.0, 1000.0, 500, 250), 1e-12)
    }

    fun testFitNeverMagnifies() {
        assertEquals(1.0, DiagramZoom.fit(100.0, 100.0, 500, 500), 0.0)
        assertEquals(1.0, DiagramZoom.fit(500.0, 500.0, 500, 500), 0.0)
    }

    fun testFitDegenerateSizesGiveOne() {
        assertEquals(1.0, DiagramZoom.fit(0.0, 100.0, 50, 50), 0.0)
        assertEquals(1.0, DiagramZoom.fit(100.0, 0.0, 50, 50), 0.0)
        assertEquals(1.0, DiagramZoom.fit(100.0, 100.0, 0, 50), 0.0)
        assertEquals(1.0, DiagramZoom.fit(100.0, 100.0, 50, 0), 0.0)
        assertEquals(1.0, DiagramZoom.fit(-1.0, 100.0, 50, 50), 0.0)
        assertEquals(1.0, DiagramZoom.fit(100.0, 100.0, -5, 50), 0.0)
    }

    fun testFitStaysInsideZoomRange() {
        assertEquals(0.1, DiagramZoom.fit(100000.0, 100000.0, 100, 100), 0.0)
    }

    fun testAnchoredOffsetRoundsHalfUp() {
        // 3 * 1.5 = 4.5 - 3 = 1.5 -> 2 (toInt would give 1)
        assertEquals(2, DiagramZoom.anchoredOffset(0, 3, 1.0, 1.5))
        // 3 * 1.4 = 4.2 - 3 = 1.2 -> 1 (ceil would give 2)
        assertEquals(1, DiagramZoom.anchoredOffset(0, 3, 1.0, 1.4))
        // 5 * 1.5 = 7.5 - 5 = 2.5 -> 3 (half-even would give 2)
        assertEquals(3, DiagramZoom.anchoredOffset(0, 5, 1.0, 1.5))
    }

    fun testAnchoredOffsetKeepsPointUnderMouse() {
        // doc point under mouse: (100+50)/1.0 = 150; at zoom 2.0 it must sit at 300 -> offset 300-50
        assertEquals(250, DiagramZoom.anchoredOffset(100, 50, 1.0, 2.0))
        // zoom out: (250+50)/2.0 = 150 at zoom 1.0 -> offset 150-50
        assertEquals(100, DiagramZoom.anchoredOffset(250, 50, 2.0, 1.0))
        // (100+50)*1.1 - 50 = 115
        assertEquals(115, DiagramZoom.anchoredOffset(100, 50, 1.0, 1.1))
    }

    fun testAnchoredOffsetSameZoomIsIdentity() {
        assertEquals(37, DiagramZoom.anchoredOffset(37, 12, 1.5, 1.5))
    }

    fun testAnchoredOffsetNeverNegative() {
        // (0+10)*0.5 - 10 = -5 -> 0
        assertEquals(0, DiagramZoom.anchoredOffset(0, 10, 1.0, 0.5))
        assertEquals(0, DiagramZoom.anchoredOffset(0, 500, 2.0, 0.1))
    }

    fun testAnchoredOffsetBadOldZoom() {
        assertEquals(30, DiagramZoom.anchoredOffset(30, 5, 0.0, 2.0))
        assertEquals(0, DiagramZoom.anchoredOffset(-4, 5, 0.0, 2.0))
    }
}
