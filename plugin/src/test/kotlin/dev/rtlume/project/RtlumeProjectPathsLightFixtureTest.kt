package dev.rtlume.project

import dev.rtlume.RtlumePlatformTestCase

/**
 * Light-fixture coverage for the [RtlumeProjectPaths.toStoredPath]/
 * [RtlumeProjectPaths.toAbsolutePath] `(Project, String)` overloads: a light
 * test fixture's root lives on the in-memory `temp:` VFS scheme, whose
 * [com.intellij.openapi.vfs.VirtualFile.toNioPath] throws
 * `UnsupportedOperationException`, unlike the plain-[java.nio.file.Path]
 * overloads [RtlumeProjectPathsTest] exercises. PLAN.md §4 M3b 第 1 輪冷讀
 * item 4: [RtlumeProjectPaths.toStoredPath] had the same bug
 * [RtlumeProjectPaths.toAbsolutePath] was fixed for in M3a - calling
 * `toNioPath()` even when it isn't needed to answer the question.
 */
class RtlumeProjectPathsLightFixtureTest : RtlumePlatformTestCase() {

    fun testToStoredPathBlankDoesNotTouchLightFixtureRoot() {
        assertEquals("", RtlumeProjectPaths.toStoredPath(project, ""))
    }

    fun testToStoredPathRelativeDoesNotTouchLightFixtureRoot() {
        assertEquals("design.f", RtlumeProjectPaths.toStoredPath(project, "design.f"))
    }

    fun testToAbsolutePathBlankDoesNotTouchLightFixtureRoot() {
        assertEquals("", RtlumeProjectPaths.toAbsolutePath(project, ""))
    }

    fun testToAbsolutePathAlreadyAbsoluteDoesNotTouchLightFixtureRoot() {
        assertEquals("/home/user/elsewhere/design.f", RtlumeProjectPaths.toAbsolutePath(project, "/home/user/elsewhere/design.f"))
    }
}
