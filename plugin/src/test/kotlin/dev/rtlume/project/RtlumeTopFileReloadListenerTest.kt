package dev.rtlume.project

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain-JUnit tests for [RtlumeTopFileReloadListener.isUnderProjectRoot]
 * (第 2 輪冷讀 item 4 / spec 5): no [com.intellij.openapi.project.Project]
 * fixture needed.
 */
class RtlumeTopFileReloadListenerTest {

    private val listener = RtlumeTopFileReloadListener()

    @Test
    fun `path inside the project root`() {
        assertTrue(listener.isUnderProjectRoot("/foo/bar/design.sv", "/foo"))
    }

    @Test
    fun `path under an unrelated root`() {
        assertFalse(listener.isUnderProjectRoot("/bar/design.sv", "/foo"))
    }

    @Test
    fun `sibling directory that merely shares the root as a string prefix`() {
        assertFalse(listener.isUnderProjectRoot("/foobar/design.sv", "/foo"))
    }

    @Test
    fun `the root path itself is not under itself`() {
        assertFalse(listener.isUnderProjectRoot("/foo", "/foo"))
    }
}
