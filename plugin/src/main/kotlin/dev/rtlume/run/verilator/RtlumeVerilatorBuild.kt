package dev.rtlume.run.verilator

import com.intellij.execution.ExecutionException
import dev.rtlume.lint.verilatorFilelistArgs
import dev.rtlume.run.filelist.Filelist
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/** File name of the shim inside the build directory. */
internal const val LINEBUF_SHIM_NAME = "rtlume_linebuf.cpp"

/**
 * PLAN.md M16 D4: stdout to a pipe is fully buffered by libc, so a killed
 * simulation loses all output. This static initializer (runs before `main`)
 * makes it line buffered. The `#include <cstdio>` line is an addition to the
 * PLAN's C++ (verbatim without it fails to compile standalone).
 */
internal const val LINEBUF_SHIM_SOURCE =
    "#include <cstdio>\n" +
        "namespace { const int rtlumeLineBuffered = std::setvbuf(stdout, nullptr, _IOLBF, BUFSIZ); }\n"

/** Name of the simulation executable inside the build directory (`-o sim`). */
internal const val SIM_EXECUTABLE_NAME = "sim"

/** First 16 hex chars of the sha256 of [name]. */
internal fun configurationNameHash(name: String): String =
    MessageDigest.getInstance("SHA-256").digest(name.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
        .take(16)

/** Replaces every character outside `[A-Za-z0-9._-]` with `_`, so a path segment can't carry shell/make metacharacters. */
internal fun sanitizeDirSegment(segment: String): String = segment.replace(Regex("[^A-Za-z0-9._-]"), "_")

/**
 * `<systemDir>/rtlume/verilator/<sanitized projectLocationHash>/<sha256(name)[0,16)>` (PLAN.md M16 D4).
 * Pure: creates nothing.
 */
internal fun verilatorBuildDir(systemDir: Path, projectLocationHash: String, configurationName: String): Path =
    systemDir.resolve("rtlume").resolve("verilator").resolve(sanitizeDirSegment(projectLocationHash))
        .resolve(configurationNameHash(configurationName))

/** Fingerprint file inside the build directory: the realpath of the verilator executable that built it. */
internal const val TOOLCHAIN_FINGERPRINT_NAME = "rtlume-toolchain.txt"

/** Characters (besides whitespace) that verilator's unquoted `make -C <Mdir>` / shell handling can't take in a path. */
internal const val UNSAFE_BUILD_PATH_CHARS = "'\"`$&;|()<>#*?[]{}!~\\:"

/** The distinct characters of [path] that are whitespace or in [UNSAFE_BUILD_PATH_CHARS]. */
internal fun unsafeBuildPathChars(path: String): List<Char> =
    path.filter { it.isWhitespace() || it in UNSAFE_BUILD_PATH_CHARS }.toList().distinct()

/**
 * Picks the first candidate base whose final build directory string
 * (`verilatorBuildDir(base, ...)`) has no whitespace or [UNSAFE_BUILD_PATH_CHARS]
 * (verilator's `make -C <Mdir>` doesn't quote it). Throws [ExecutionException]
 * listing the offending characters when every candidate is rejected.
 */
internal fun chooseBuildDir(candidates: List<Path>, projectLocationHash: String, configurationName: String): Path {
    val rejected = mutableListOf<String>()
    for (base in candidates) {
        val dir = verilatorBuildDir(base, projectLocationHash, configurationName)
        val bad = unsafeBuildPathChars(dir.toString())
        if (bad.isEmpty()) return dir
        rejected += "$dir (${bad.joinToString(" ") { if (it.isWhitespace()) "whitespace" else "'$it'" }})"
    }
    throw ExecutionException(
        "Couldn't find a build directory location whose path is free of whitespace and shell characters " +
            "(rejected: ${rejected.joinToString("; ")}). verilator's make step can't handle them in --Mdir.",
    )
}

/** Marker make prints when a prerequisite (e.g. a header from a moved SDK) no longer exists. */
internal const val MAKE_NO_RULE_MARKER = "No rule to make target"

/**
 * Collects process output chunk by chunk and remembers whether [MAKE_NO_RULE_MARKER]
 * appeared, even when split across two chunks.
 */
internal class MakeNoRuleDetector {
    private var tail = ""

    @Volatile
    var seen: Boolean = false
        private set

    @Synchronized
    fun onText(text: String) {
        if (seen) return
        val window = tail + text
        if (MAKE_NO_RULE_MARKER in window) {
            seen = true
            tail = ""
        } else {
            tail = window.takeLast(MAKE_NO_RULE_MARKER.length - 1)
        }
    }
}

/** Only a make failure (exit 2) whose output named a missing rule means the build directory is stale. */
internal fun shouldDeleteBuildDir(exitCode: Int, sawNoRuleToMake: Boolean): Boolean = exitCode == 2 && sawNoRuleToMake

/** The realpath of [path], or [path] itself when it can't be resolved. */
internal fun realPathOrSelf(path: String): String =
    try {
        Path.of(path).toRealPath().toString()
    } catch (e: Exception) {
        path
    }

/** Deletes [dir] recursively without following symlinks (a link is removed, never its target). Missing dir is fine. */
internal fun deleteRecursivelyNoFollow(dir: Path) {
    if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return
    Files.walkFileTree(
        dir,
        object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(d: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.deleteIfExists(d)
                return FileVisitResult.CONTINUE
            }
        },
    )
}

/**
 * Prepares the persistent build directory: if the fingerprint file doesn't
 * contain exactly [verilatorRealPath] (missing, different, unreadable), the
 * whole directory is deleted (stale `*.d` files point into the old verilator
 * install and make fails permanently), then it is recreated and the new
 * fingerprint written.
 */
internal fun prepareBuildDir(buildDir: Path, verilatorRealPath: String) {
    val fingerprint = buildDir.resolve(TOOLCHAIN_FINGERPRINT_NAME)
    val current = try {
        if (Files.isRegularFile(fingerprint)) Files.readString(fingerprint, StandardCharsets.UTF_8) else null
    } catch (e: IOException) {
        null
    }
    if (current != verilatorRealPath) {
        deleteRecursivelyNoFollow(buildDir)
        Files.createDirectories(buildDir)
        Files.writeString(fingerprint, verilatorRealPath, StandardCharsets.UTF_8)
    }
}

/**
 * Writes the line-buffer shim into [buildDir] (created if missing) and returns
 * its path. Content already identical: the file is left alone so its mtime
 * does not trigger a rebuild. A shim that can't be read (e.g. not valid UTF-8)
 * counts as different and is overwritten.
 */
internal fun writeLinebufShim(buildDir: Path): Path {
    Files.createDirectories(buildDir)
    val shim = buildDir.resolve(LINEBUF_SHIM_NAME)
    val current = try {
        if (Files.isRegularFile(shim)) Files.readString(shim, StandardCharsets.UTF_8) else null
    } catch (e: IOException) {
        null
    }
    if (current != LINEBUF_SHIM_SOURCE) Files.writeString(shim, LINEBUF_SHIM_SOURCE, StandardCharsets.UTF_8)
    return shim
}

/**
 * The verilator build argv (without the executable), PLAN.md M16 D3:
 * `--binary --quiet -j 0 --Mdir <buildDir> -o sim [--top-module X] [-Wno-fatal]
 * [--trace] <filelist args> -I<parent dir of each source, distinct>
 * <extraArgs> <shim>`. Personal defines are not passed (same as iverilog).
 */
internal fun verilatorBuildArgs(
    buildDir: Path,
    filelist: Filelist,
    topModule: String,
    warningsFatal: Boolean,
    traceEnabled: Boolean,
    extraArgs: List<String>,
    shim: Path,
): List<String> {
    val args = mutableListOf("--binary", "--quiet", "-j", "0", "--Mdir", buildDir.toString(), "-o", SIM_EXECUTABLE_NAME)
    if (topModule.isNotBlank()) args += listOf("--top-module", topModule)
    if (!warningsFatal) args += "-Wno-fatal"
    if (traceEnabled) args += "--trace"
    args += verilatorFilelistArgs(filelist, emptyList())
    filelist.files.mapNotNull { Path.of(it).parent?.toString() }.distinct().forEach { args += "-I$it" }
    args += extraArgs
    args += shim.toString()
    return args
}
