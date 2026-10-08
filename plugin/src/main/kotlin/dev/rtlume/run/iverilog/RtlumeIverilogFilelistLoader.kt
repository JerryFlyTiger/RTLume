package dev.rtlume.run.iverilog

import dev.rtlume.project.RtlumeProjectPaths
import dev.rtlume.run.filelist.Filelist
import dev.rtlume.run.filelist.FilelistParser
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Parses [filelistFile] with its own directory as cwd (the same cwd a
 * right-click-created `.f` configuration gets). Never throws: a missing file,
 * an unreadable one or any parser diagnostic yields null so the caller can
 * fall back to single-file mode.
 */
internal fun parseFilelistOrNull(filelistFile: Path): Filelist? {
    val cwd = filelistFile.parent ?: return null
    val parser = FilelistParser(cwd, System.getenv()) { p ->
        if (!Files.isRegularFile(p)) {
            null
        } else {
            try {
                Files.readString(p)
            } catch (e: IOException) {
                null
            }
        }
    }
    return try {
        parser.parse(filelistFile).takeIf { it.diagnostics.isEmpty() }
    } catch (e: RuntimeException) {
        null
    }
}

/**
 * Resolves the stored project `buildFile` setting to an absolute, normalized
 * path: an absolute value is kept, a relative one is resolved against
 * [projectRoot] (null root leaves it relative).
 */
internal fun resolveBuildFilelist(projectRoot: Path?, buildFile: String): Path =
    Path.of(RtlumeProjectPaths.toAbsolutePath(projectRoot, buildFile)).normalize()
