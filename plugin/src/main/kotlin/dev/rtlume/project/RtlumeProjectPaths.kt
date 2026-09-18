package dev.rtlume.project

import com.intellij.openapi.project.BaseProjectDirectories.Companion.getBaseDirectories
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Path
import java.nio.file.Paths

/**
 * The single filesystem root RTLume project settings and the LSP client
 * agree a project has ([dev.rtlume.lsp.RtlumeLspClientDescriptor] is a
 * [com.intellij.platform.lsp.api.ProjectWideLspClientDescriptor], built from
 * the same [com.intellij.openapi.project.BaseProjectDirectories]).
 */
object RtlumeProjectPaths {

    fun projectRoot(project: Project): VirtualFile? = project.getBaseDirectories().firstOrNull()

    /**
     * PLAN.md §4 M3a spec 1: store paths inside the project relative to its
     * root, absolute otherwise.
     *
     * Mirrors [toAbsolutePath]'s fix (item 7 below): [projectRoot]'s
     * [com.intellij.openapi.vfs.VirtualFile.toNioPath] is only called when
     * [absolutePath] is actually blank-or-absolute-worth relativizing -
     * calling it unconditionally throws `UnsupportedOperationException`
     * against a light test fixture's in-memory `temp:` root even when
     * [absolutePath] is blank or already relative and [toStoredPath] below
     * would have returned early without touching the root anyway.
     */
    fun toStoredPath(project: Project, absolutePath: String): String {
        if (absolutePath.isBlank()) return absolutePath
        if (!Paths.get(absolutePath).isAbsolute) return absolutePath
        return toStoredPath(projectRoot(project)?.toNioPath(), absolutePath)
    }

    /**
     * The inverse of [toStoredPath] (PLAN.md §4 M3a spec 2: "送出的一律是絕對路徑").
     * Returns an absolute path whenever there's a project root to resolve a
     * relative [storedPath] against; with no root ([projectRoot] returned
     * `null`), a relative [storedPath] is returned unchanged, same as
     * [toAbsolutePath] below (item 7).
     *
     * [projectRoot]'s [com.intellij.openapi.vfs.VirtualFile.toNioPath] is
     * only called when [storedPath] is actually relative: an already-absolute
     * [storedPath] (PLAN.md §4 M3b spec 2's `formatFlagfile`, once resolved
     * from the project settings text field, is always absolute) must not pay
     * for - or fail on - a project root that has no real filesystem path
     * (e.g. a light test fixture's in-memory `temp:` root, which throws
     * `UnsupportedOperationException` from `toNioPath()`).
     */
    fun toAbsolutePath(project: Project, storedPath: String): String {
        if (storedPath.isBlank()) return storedPath
        if (Paths.get(storedPath).isAbsolute) return storedPath
        return toAbsolutePath(projectRoot(project)?.toNioPath(), storedPath)
    }

    /**
     * Pure path math behind [toStoredPath]/[toAbsolutePath] - split out so it
     * can be unit-tested without a [Project] fixture (see
     * [dev.rtlume.project.RtlumeProjectPathsTest]).
     *
     * A project shared or reopened at a different path on disk doesn't
     * silently point at the wrong file, while a path genuinely outside the
     * project still round-trips.
     */
    fun toStoredPath(root: Path?, absolutePath: String): String {
        if (absolutePath.isBlank()) return absolutePath
        if (root == null) return absolutePath
        val target = Paths.get(absolutePath)
        if (!target.isAbsolute) return absolutePath
        return runCatching { root.relativize(target) }
            .getOrNull()
            ?.takeIf { !it.startsWith("..") }
            ?.toString()
            ?: absolutePath
    }

    fun toAbsolutePath(root: Path?, storedPath: String): String {
        if (storedPath.isBlank()) return storedPath
        val path = Paths.get(storedPath)
        if (path.isAbsolute) return storedPath
        if (root == null) return storedPath
        return root.resolve(path).normalize().toString()
    }
}
