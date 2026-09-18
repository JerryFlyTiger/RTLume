package dev.rtlume.project

import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Plain-JUnit tests for the pure path math behind [RtlumeProjectPaths]
 * (PLAN.md §4 M3a spec 1/2): no [com.intellij.openapi.project.Project]
 * fixture needed.
 */
class RtlumeProjectPathsTest {

    private val root = Paths.get("/home/user/project")

    @Test
    fun `path inside the project root is stored relative`() {
        assertEquals("design.f", RtlumeProjectPaths.toStoredPath(root, "/home/user/project/design.f"))
    }

    @Test
    fun `path in a subdirectory is stored relative`() {
        assertEquals(
            Paths.get("sub", "design.f").toString(),
            RtlumeProjectPaths.toStoredPath(root, "/home/user/project/sub/design.f"),
        )
    }

    @Test
    fun `path outside the project root is stored absolute`() {
        assertEquals("/home/user/elsewhere/design.f", RtlumeProjectPaths.toStoredPath(root, "/home/user/elsewhere/design.f"))
    }

    @Test
    fun `blank path round-trips as blank`() {
        assertEquals("", RtlumeProjectPaths.toStoredPath(root, ""))
        assertEquals("", RtlumeProjectPaths.toAbsolutePath(root, ""))
    }

    @Test
    fun `no project root leaves the path unchanged`() {
        assertEquals("/home/user/project/design.f", RtlumeProjectPaths.toStoredPath(null, "/home/user/project/design.f"))
        assertEquals("design.f", RtlumeProjectPaths.toAbsolutePath(null, "design.f"))
    }

    @Test
    fun `relative stored path resolves to absolute under the root`() {
        assertEquals("/home/user/project/design.f", RtlumeProjectPaths.toAbsolutePath(root, "design.f"))
    }

    @Test
    fun `absolute stored path is returned unchanged by toAbsolutePath`() {
        assertEquals("/home/user/elsewhere/design.f", RtlumeProjectPaths.toAbsolutePath(root, "/home/user/elsewhere/design.f"))
    }

    @Test
    fun `stored then resolved path round-trips to the original absolute path`() {
        val absolute = "/home/user/project/sub/design.f"
        val stored = RtlumeProjectPaths.toStoredPath(root, absolute)
        assertEquals(absolute, RtlumeProjectPaths.toAbsolutePath(root, stored))
    }
}
