package dev.rtlume.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain-JUnit tests for [RtlumeLigatureDefaults.shouldEnableLigatures]:
 * all eight combinations of the three booleans it decides on.
 */
class RtlumeLigatureDefaultsTest {

    @Test
    fun `enables only when RTLume, new user, and not already applied`() {
        assertTrue(RtlumeLigatureDefaults.shouldEnableLigatures(isRtlumeProduct = true, isNewUserSession = true, alreadyApplied = false))
    }

    @Test
    fun `does not enable when not the RTLume product`() {
        assertFalse(RtlumeLigatureDefaults.shouldEnableLigatures(isRtlumeProduct = false, isNewUserSession = true, alreadyApplied = false))
        assertFalse(RtlumeLigatureDefaults.shouldEnableLigatures(isRtlumeProduct = false, isNewUserSession = true, alreadyApplied = true))
        assertFalse(RtlumeLigatureDefaults.shouldEnableLigatures(isRtlumeProduct = false, isNewUserSession = false, alreadyApplied = false))
        assertFalse(RtlumeLigatureDefaults.shouldEnableLigatures(isRtlumeProduct = false, isNewUserSession = false, alreadyApplied = true))
    }

    @Test
    fun `does not enable when not a new user session`() {
        assertFalse(RtlumeLigatureDefaults.shouldEnableLigatures(isRtlumeProduct = true, isNewUserSession = false, alreadyApplied = false))
        assertFalse(RtlumeLigatureDefaults.shouldEnableLigatures(isRtlumeProduct = true, isNewUserSession = false, alreadyApplied = true))
    }

    @Test
    fun `does not enable when already applied in a previous session`() {
        assertFalse(RtlumeLigatureDefaults.shouldEnableLigatures(isRtlumeProduct = true, isNewUserSession = true, alreadyApplied = true))
    }
}
