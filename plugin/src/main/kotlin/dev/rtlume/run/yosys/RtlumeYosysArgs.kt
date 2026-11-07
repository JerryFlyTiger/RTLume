package dev.rtlume.run.yosys

import dev.rtlume.run.filelist.Filelist
import java.nio.file.Path

/**
 * The yosys command line for a quick synthesis check (PLAN.md M20).
 * [args] follows the yosys executable. [notes] are filelist entries yosys has
 * no equivalent for (printed at the top of the console). A non-empty [errors]
 * means yosys must not be started: an entry cannot be written safely.
 */
data class YosysInvocation(
    val args: List<String>,
    val notes: List<String>,
    val errors: List<String>,
)

/**
 * The `read_verilog` part of a yosys run (see [yosysReadCommand]): [command] is
 * the whole command, [notes] and [errors] as in [YosysInvocation]. With a
 * non-empty [errors] the [command] is incomplete and MUST NOT be run: the unsafe
 * entries were left out of it, and with no source files it names no file at all.
 */
data class YosysRead(val command: String, val notes: List<String>, val errors: List<String>)

/**
 * argv: `-Q -T` (no banner, no footer), then one `-p` per command:
 * 1. `read_verilog -sv <-D...> <-I...> <files...>` (see [yosysReadCommand]);
 * 2. `hierarchy -check -top <top>`, or `-auto-top` when [topModule] is blank;
 * 3. `synth`; 4. `stat`.
 *
 * The caller MUST start the yosys process with [workingDirectory] as its
 * working directory: an include directory may be written relative to it.
 * [canonicalize] resolves symbolic links (production: `Path::toRealPath`; it
 * may throw, then the path is not made relative).
 *
 * The top module must be a plain identifier, otherwise it is an error. The
 * [YosysRead.notes] and [YosysRead.errors] of [yosysReadCommand] come first,
 * then the error of the top module.
 */
fun yosysInvocation(
    filelist: Filelist,
    topModule: String?,
    workingDirectory: Path,
    canonicalize: (Path) -> Path,
): YosysInvocation {
    val read = yosysReadCommand(filelist, workingDirectory, canonicalize)
    val errors = read.errors.toMutableList()

    val top = topModule?.trim().orEmpty()
    val hierarchy = if (top.isEmpty()) {
        "hierarchy -check -auto-top"
    } else {
        if (!TOP_PATTERN.matches(top)) errors += "Top module '$top' is not a plain identifier."
        "hierarchy -check -top $top"
    }

    val args = listOf(
        "-Q", "-T",
        "-p", read.command,
        "-p", hierarchy,
        "-p", "synth",
        "-p", "stat",
    )
    return YosysInvocation(args, read.notes, errors)
}

/**
 * The `read_verilog` command of a yosys run: [command] is
 * `read_verilog -sv <-D...> <-I...> <files...>` (options before the files:
 * yosys only reads options up to the first file name). [notes] are the ignored
 * filelist entries, [errors] the entries that cannot be written safely, and an
 * empty source list. The caller checks [errors] before running [command], and
 * validates anything it adds after it (a top module name goes into the same
 * yosys command language; a `;` would start another command).
 * Files are `filelist.files` in order, then `filelist.libfiles` (read as
 * ordinary sources; yosys has no library mode that matches `-v`), without
 * duplicates (yosys fails with "Re-definition of module" on a repeated file).
 *
 * The caller MUST start the yosys process with [workingDirectory] as its
 * working directory: an include directory may be written relative to it.
 * [canonicalize] resolves symbolic links (production: `Path::toRealPath`; it
 * may throw, then the path is not made relative).
 *
 * Quoting rules, measured with yosys 0.70+post (each case run through `-p`):
 * - A file name is always written in double quotes. Inside quotes spaces, `;`,
 *   `$` and `#` are kept as they are, and `"` is written `\"`. Errors:
 *   a `"` followed by a space (yosys reads it as the closing quote whatever
 *   precedes it), a `\` as the last character (it escapes the closing
 *   quote), a glob character `*`, `?` or `[` (yosys expands it and may read
 *   other files), a `\` anywhere (yosys expands file names with glob(3), where
 *   `\` is the escape character: with a sibling of the same name minus the
 *   backslash it silently reads the wrong file), and a control character.
 *   Windows paths are not supported: they end up as errors.
 *   Always quoting is simpler than deciding per path, and a quoted plain path
 *   behaves like an unquoted one.
 * - Option values cannot be quoted. yosys cuts quotes only off a token that
 *   starts with one, and it parses `-I`/`-D` before that: `"-DV=1"` is read as
 *   a file name, and `-I "dir"` keeps the quote characters in the directory
 *   name (the include is then not found). So `-I<dir>` and `-DNAME=value`
 *   are written bare, and an entry with a space, `"`, `;` (it ends the
 *   command) or a control character is an error; a define also with `\`
 *   (an include directory may contain `\`: `-I` is not glob-expanded). Only ASCII whitespace counts
 *   (NBSP and U+3000 work). An include directory with a space is written
 *   relative to [workingDirectory] when it lies under it (`-I.` for the
 *   directory itself, never `..`; compared by path elements, first as given,
 *   then after [canonicalize]), and only when the absolute form is unsafe.
 *   The as-given comparison is skipped when the directory or the working
 *   directory has a `.` or `..` element (a lexical match could differ from the
 *   physical one across a symbolic link); [canonicalize] resolves those.
 *   The remainder is checked again; otherwise it is an error. Glob characters
 *   are not expanded by `-I`.
 *
 * Include lookup: yosys looks for an `include` file next to the file that
 * contains the directive, whatever the working directory (measured: a file in
 * `sp ace/` including a sibling header, run from another directory, with no
 * `-I`; also a nested `sub/n.svh` relative to the including file's directory).
 * So, unlike [dev.rtlume.run.verilator.verilatorBuildArgs], no `-I` for each
 * source's parent directory is added; only the filelist's include directories.
 *
 * Ignored (a note each): `libdirs`, `libexts` (no `-y` / `+libext+`),
 * `unknownArgs` (one note), and a define with an empty name.
 */
fun yosysReadCommand(
    filelist: Filelist,
    workingDirectory: Path,
    canonicalize: (Path) -> Path,
): YosysRead {
    val notes = mutableListOf<String>()
    val errors = mutableListOf<String>()

    val read = mutableListOf("read_verilog", "-sv")
    for ((name, value) in filelist.defines) {
        if (name.isEmpty()) {
            notes += "Ignored a define with an empty name."
            continue
        }
        val token = if (value == null) "-D$name" else "-D$name=$value"
        val bad = unsafeBareToken(token, allowBackslash = false)
        if (bad != null) errors += "Define '$token' cannot be passed to yosys: $bad."
        else read += token
    }
    for (dir in filelist.incdirs) {
        val bad = unsafeBareToken(dir, allowBackslash = true)
        if (bad == null) {
            read += "-I$dir"
            continue
        }
        val relative = relativeToWorkingDirectory(dir, workingDirectory, canonicalize)
        val badRelative = relative?.let { unsafeBareToken(it, allowBackslash = true) }
        if (relative != null && badRelative == null) read += "-I$relative"
        else errors += "Include directory '$dir' cannot be passed to yosys: ${badRelative ?: bad}" +
            if (relative != null) " (also relative to the working directory)." else "."
    }
    val sources = (filelist.files + filelist.libfiles).distinct()
    if (sources.isEmpty()) errors += "No source files to read."
    for (file in sources) {
        val bad = unsafeQuotedToken(file)
        if (bad != null) errors += "Path '$file' cannot be passed to yosys: $bad."
        else read += "\"" + file.replace("\"", "\\\"") + "\""
    }

    if (filelist.libdirs.isNotEmpty()) {
        notes += "Ignored library directories (-y): ${filelist.libdirs.joinToString(", ")}. yosys has no equivalent."
    }
    if (filelist.libexts.isNotEmpty()) {
        notes += "Ignored library extensions (+libext+): ${filelist.libexts.joinToString(", ")}. yosys has no equivalent."
    }
    if (filelist.unknownArgs.isNotEmpty()) {
        notes += "Ignored unknown filelist arguments: ${filelist.unknownArgs.joinToString(" ")}."
    }

    return YosysRead(read.joinToString(" "), notes, errors)
}

internal val TOP_PATTERN = Regex("[A-Za-z_][A-Za-z0-9_$]*")

private fun hasControlChar(s: String) = s.any { it.isISOControl() }

/**
 * [dir] relative to [workingDirectory] when it lies under it, or null. Never
 * produces `..`; the directory itself is ".".
 */
private fun relativeToWorkingDirectory(dir: String, workingDirectory: Path, canonicalize: (Path) -> Path): String? {
    try {
        val d = Path.of(dir)
        if (!workingDirectory.isAbsolute || !d.isAbsolute) return null
        if (workingDirectory.normalize() == workingDirectory && d.normalize() == d) {
            remainder(workingDirectory, d)?.let { return it }
        }
        val cw = canonicalize(workingDirectory)
        val cd = canonicalize(d)
        if (!cw.isAbsolute || !cd.isAbsolute) return null
        return remainder(cw, cd)
    } catch (e: Exception) {
        return null
    }
}

private fun remainder(base: Path, dir: Path): String? {
    if (!dir.startsWith(base)) return null
    if (dir.nameCount == base.nameCount) return "."
    val rel = dir.subpath(base.nameCount, dir.nameCount)
    if (rel.any { it.toString() == ".." }) return null
    return rel.toString()
}

/** Why [token] cannot be written bare in a yosys command, or null if it can. */
private fun unsafeBareToken(token: String, allowBackslash: Boolean): String? = when {
    hasControlChar(token) -> "it contains a control character"
    ' ' in token -> "it contains whitespace and yosys cannot quote option values"
    '"' in token -> "it contains a double quote and yosys cannot quote option values"
    !allowBackslash && '\\' in token -> "it contains a backslash"
    ';' in token -> "it contains ';', which ends a yosys command"
    else -> null
}

/** Why [path] cannot be written in double quotes in a yosys command, or null if it can. */
private fun unsafeQuotedToken(path: String): String? = when {
    hasControlChar(path) -> "it contains a control character (for example a newline)"
    '\\' in path -> "it contains a backslash, which yosys's glob expansion treats as an escape character"
    path.contains("\" ") -> "it contains a double quote followed by a space"
    path.any { it == '*' || it == '?' || it == '[' } -> "it contains a glob character (*, ? or [) that yosys expands"
    else -> null
}
