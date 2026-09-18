package dev.rtlume.run.filelist

import java.nio.file.Path

/**
 * Parses slang-dialect `.f` filelists (PLAN.md §4 M5a spec 2). Pure Kotlin -
 * no IntelliJ API - so it is unit-testable without a platform fixture; cwd,
 * environment and file reading are all injected.
 *
 * Only this dialect (slang, `external/slang` v11.0) is supported. iverilog's
 * `.f` dialect differs (no `-F`, no `-I`/`-D`, no `$VAR`/`${VAR}` - see
 * PLAN.md §4 M5 開工前偵察 2 for the full table) and is never parsed
 * directly; [toIverilogArgs] instead emits only the subset both tools agree
 * on.
 *
 * Path resolution model (M5a 第 2 輪冷讀 item 2, against `Driver.cpp:137-598`
 * and `text/Glob.cpp:230-260`): everything that resolves a relative path -
 * `-F`'s own path argument included - resolves against [State.currentCwd],
 * never against the directory of the file currently being parsed.
 * [State.currentCwd] starts at [cwd] (the constructor parameter, i.e. the
 * run configuration's actual working directory) and is unaffected by `-f`
 * - matching real slang, where `-f` never calls `fs::current_path`.
 * Entering a file via `-F` pushes [State.currentCwd] to that file's own
 * directory for the duration of parsing its content (mirroring slang's real
 * `fs::current_path(path.parent_path())`/`fs::current_path(prev)` pair
 * around `parseCommandLine` in `processCommandFiles`), then restores it on
 * the way back out. Because `-F`'s own path is globbed *before* that push
 * (`Driver.cpp:548-557` calls `svGlob({}, pattern, ...)` with an empty base
 * path, which `text/Glob.cpp:230-260` resolves against the process's actual
 * cwd), a nested `-F`'s pattern resolves against whatever [State.currentCwd]
 * already is at that point - the enclosing `-F`'s directory if there is
 * one, or [cwd] otherwise - never against the immediate including file's
 * own directory when that file was itself reached via `-f`.
 */
class FilelistParser(
    private val cwd: Path,
    private val env: Map<String, String>,
    private val readFile: (Path) -> String?,
) {
    /** Parses [path] (resolved against [cwd] first if relative) and everything it (transitively) includes. */
    fun parse(path: Path): Filelist = State().run(resolveAgainst(cwd, path.toString()))

    /**
     * All state accumulated while parsing one [parse] call, built fresh each
     * time (M5a 第 2 輪冷讀 item 1): these fields used to live directly on
     * [FilelistParser], so a second [parse] call on the same instance leaked
     * the first call's results into the second's. A private per-call state
     * object makes that leakage impossible by construction, rather than
     * relying on every field being remembered and reset by hand.
     */
    private inner class State {
        // `files`/`incdirs`/`libdirs`/`libfiles` are LinkedHashSets, not Lists:
        // real iverilog rejects a module declared twice (M5a 第 1 輪冷讀 item 1),
        // which a diamond `-f`/`-F` include (the same leaf reached two different
        // ways) produces unless duplicates are dropped, first occurrence kept.
        // `libexts` and `defines` are not de-duplicated this way - nothing in
        // the cold-read flagged them, and a repeated define is expected to keep
        // overwriting (matching a plain `Map`'s semantics, which `defines`
        // already had).
        val files = linkedSetOf<String>()
        val incdirs = linkedSetOf<String>()
        val defines = linkedMapOf<String, String?>()
        val libdirs = linkedSetOf<String>()
        val libexts = mutableListOf<String>()
        val libfiles = linkedSetOf<String>()
        val unknownArgs = mutableListOf<String>()
        val diagnostics = mutableListOf<FilelistDiagnostic>()
        val stack = mutableListOf<Path>()

        var currentCwd: Path = cwd

        fun run(absPath: Path): Filelist {
            processFile(absPath)
            return Filelist(
                files.toList(),
                incdirs.toList(),
                defines.toMap(),
                libdirs.toList(),
                libexts.toList(),
                libfiles.toList(),
                unknownArgs.toList(),
                diagnostics.toList(),
            )
        }

        private fun processFile(absPath: Path) {
            if (stack.contains(absPath)) {
                diagnostics += FilelistDiagnostic(absPath.toString(), null, "cyclic include of $absPath")
                return
            }
            val content = readFile(absPath)
            if (content == null) {
                diagnostics += FilelistDiagnostic(absPath.toString(), null, "file not found: $absPath")
                return
            }

            stack.add(absPath)
            val rawTokens = tokenize(content, absPath, diagnostics)
            val tokens = rawTokens.map { substituteEnvVars(it, env, absPath, diagnostics) }

            var idx = 0
            fun nextArg(flagLine: String): String? {
                if (idx >= tokens.size) {
                    diagnostics += FilelistDiagnostic(absPath.toString(), null, "$flagLine is missing its argument")
                    return null
                }
                return tokens[idx++]
            }

            while (idx < tokens.size) {
                val tok = tokens[idx++]
                when {
                    tok == "-f" -> nextArg("-f")?.let { processFile(resolveAgainst(currentCwd, it)) }
                    // -F's own path resolves against currentCwd, same as
                    // everything else - see the class KDoc (M5a 第 2 輪冷讀 item 2).
                    tok == "-F" -> nextArg("-F")?.let {
                        val target = resolveAgainst(currentCwd, it)
                        val saved = currentCwd
                        currentCwd = target.parent ?: currentCwd
                        processFile(target)
                        currentCwd = saved
                    }

                    // -I / --include-directory / +incdir+ (M5a 第 1 輪冷讀 items
                    // 6, 7, 8): comma-separated multi-values, the long alias, and
                    // the `-I=value`/`--include-directory=value` spellings.
                    tok == "-I" || tok == "--include-directory" -> nextArg(tok)?.let { addIncdirs(it) }
                    tok.startsWith("-I") && tok.length > 2 -> addIncdirs(tok.substring(2).removePrefix("="))
                    tok.startsWith("--include-directory=") -> addIncdirs(tok.substringAfter('='))
                    tok.startsWith("+incdir+") ->
                        tok.removePrefix("+incdir+").split('+').filter { it.isNotEmpty() }.forEach { addIncdirs(it) }

                    tok == "-D" || tok == "--define-macro" -> nextArg(tok)?.let { addDefine(it) }
                    tok.startsWith("-D") && tok.length > 2 -> addDefine(tok.substring(2).removePrefix("="))
                    tok.startsWith("--define-macro=") -> addDefine(tok.substringAfter('='))
                    tok.startsWith("+define+") ->
                        tok.removePrefix("+define+").split('+').filter { it.isNotEmpty() }.forEach { addDefine(it) }

                    // -y/-Y/-v (M5a 第 2 輪冷讀 item 4, CommandLine.cpp:482-
                    // 508,755-779): tryGroupOrPrefix handles the concatenated
                    // (`-ylib`) and `=` (`-y=lib`) spellings uniformly for every
                    // single-char value-taking option, the same as -I/-D above.
                    tok == "-y" || tok == "--libdir" -> nextArg(tok)?.let { addLibdirs(it) }
                    tok.startsWith("-y") && tok.length > 2 -> addLibdirs(tok.substring(2).removePrefix("="))
                    tok.startsWith("--libdir=") -> addLibdirs(tok.substringAfter('='))

                    tok == "-Y" || tok == "--libext" -> nextArg(tok)?.let { addLibexts(it) }
                    tok.startsWith("-Y") && tok.length > 2 -> addLibexts(tok.substring(2).removePrefix("="))
                    tok.startsWith("--libext=") -> addLibexts(tok.substringAfter('='))
                    tok.startsWith("+libext+") ->
                        tok.removePrefix("+libext+").split('+').filter { it.isNotEmpty() }.forEach { addLibexts(it) }

                    tok == "-v" || tok == "--libfile" -> nextArg(tok)?.let { addLibfiles(it) }
                    tok.startsWith("-v") && tok.length > 2 -> addLibfiles(tok.substring(2).removePrefix("="))
                    tok.startsWith("--libfile=") -> addLibfiles(tok.substringAfter('='))

                    // Recognized slang-only arguments (M5a spec 2): not part of the
                    // `.f` dialect's file/include/define vocabulary, so neither a
                    // diagnostic nor unknownArgs entry is warranted - just skip them
                    // (and their value, for the ones that take one).
                    tok == "--single-unit" -> {}
                    tok == "--top" -> nextArg("--top")

                    // -C (M5a 第 2 輪冷讀 item 5, Driver.cpp:157-164,1408-1410):
                    // unlike -f/-F, this names a *unit listing* file (its own
                    // restricted syntax, one compilation unit per line) that
                    // this parser doesn't implement. Reporting it explicitly,
                    // rather than silently treating it as just another
                    // value-consuming unknown flag, means its contents aren't
                    // lost without any indication of why.
                    tok == "-C" -> nextArg("-C")?.let {
                        diagnostics += FilelistDiagnostic(
                            absPath.toString(),
                            null,
                            "-C is not supported: unit listing '$it' was not read",
                        )
                    }

                    // Other slang flags that consume the next token as their value
                    // (Driver.cpp addStandardArgs, M5a 第 1 輪冷讀 item 7) - must not
                    // fall through to the bare-token case below, or e.g. `1ns/1ps`
                    // after `--timescale` would be added to `files` as if it were a
                    // source file.
                    tok in VALUE_CONSUMING_UNKNOWN_FLAGS -> {
                        unknownArgs += tok
                        nextArg(tok)?.let { unknownArgs += it }
                    }

                    tok.startsWith("-") || tok.startsWith("+") -> unknownArgs += tok
                    else -> files += resolveAgainst(currentCwd, tok).toString()
                }
            }

            stack.removeAt(stack.size - 1)
        }

        private fun addIncdirs(raw: String) =
            raw.split(',').filter { it.isNotEmpty() }.forEach { incdirs += resolveAgainst(currentCwd, it).toString() }

        private fun addLibdirs(raw: String) =
            raw.split(',').filter { it.isNotEmpty() }.forEach { libdirs += resolveAgainst(currentCwd, it).toString() }

        private fun addLibexts(raw: String) = raw.split(',').filter { it.isNotEmpty() }.forEach { libexts += it }

        private fun addLibfiles(raw: String) =
            raw.split(',').filter { it.isNotEmpty() }.forEach { libfiles += resolveAgainst(currentCwd, it).toString() }

        private fun addDefine(entry: String) {
            val eq = entry.indexOf('=')
            if (eq < 0) defines[entry] = null else defines[entry.substring(0, eq)] = entry.substring(eq + 1)
        }
    }
}

/**
 * Slang flags, beyond the ones [FilelistParser] gives special handling
 * above, that consume the following token as their value (surveyed from
 * `Driver.cpp`'s `addStandardArgs`, M5a 第 1 輪冷讀 item 7, plus
 * `--suppress-warnings`/`--suppress-macro-warnings` from `Driver.cpp:429-
 * 450`, M5a 第 2 輪冷讀 item 3; `-C` is deliberately *not* here - it gets its
 * own diagnostic above instead, see [FilelistParser]'s `-C` handling).
 * Listed so their value isn't mistaken for a source file; the flag and its
 * value are both recorded in [Filelist.unknownArgs] rather than dropped,
 * since this parser doesn't otherwise understand what they mean.
 */
private val VALUE_CONSUMING_UNKNOWN_FLAGS = setOf(
    "--std", "-j", "--threads", "--libmap", "--dir-prefix", "--exclude-ext", "--isystem",
    "-U", "--undefine-macro", "--max-include-depth", "--translate-off-format", "--map-keyword-version",
    "--max-parse-depth", "--max-lexer-errors", "-G", "-L", "--defaultLibName", "--define-system-task",
    "--max-hierarchy-depth", "--max-generate-steps", "--max-constexpr-depth", "--max-constexpr-steps",
    "--max-constant-size", "--constexpr-backtrace-limit", "--max-instance-array", "--max-enum-values",
    "--max-udp-coverage-notes", "-T", "--timing", "--timescale", "--compat", "--diag-column-unit",
    "--diag-hierarchy", "--diag-json", "--error-limit", "-W", "--waiver-file", "--Mall", "--all-deps",
    "--Minclude", "--include-deps", "--Mmodule", "--module-deps", "--depfile-target",
    "--max-case-analysis-steps", "--max-loop-analysis-steps", "--cmd-ignore", "--cmd-rename",
    "--ignore-directive", "--suppress-warnings", "--suppress-macro-warnings",
)

/** Resolves [raw] against [base] unless it is already absolute, then normalizes. */
private fun resolveAgainst(base: Path, raw: String): Path {
    val p = base.fileSystem.getPath(raw)
    return (if (p.isAbsolute) p else base.resolve(p)).normalize()
}

// `${...}`/`$(...)` accept any character up to the matching closing
// delimiter as the variable name - not just identifier characters; only the
// unbraced `$VAR` form is restricted to identifier characters (OS.cpp:371-
// 402, M5a 第 1 輪冷讀 item 9). If no closing delimiter is found, the regex
// simply doesn't match, so the text is left untouched - matching slang's
// "don't try to expand, just return what we collected".
private val ENV_VAR_PATTERN = Regex("""\$\{([^}]*)}|\$\(([^)]*)\)|\$([A-Za-z_][A-Za-z0-9_]*)""")

/** Expands `$VAR`, `$(VAR)` and `${VAR}` (M5a spec 2); an undefined variable becomes empty and is reported. */
private fun substituteEnvVars(
    token: String,
    env: Map<String, String>,
    sourcePath: Path,
    diagnostics: MutableList<FilelistDiagnostic>,
): String = ENV_VAR_PATTERN.replace(token) { m ->
    val name = m.groupValues[1].ifEmpty { m.groupValues[2] }.ifEmpty { m.groupValues[3] }
    env[name] ?: run {
        diagnostics += FilelistDiagnostic(sourcePath.toString(), null, "undefined environment variable: $name")
        ""
    }
}

/**
 * Splits [content] into whitespace-separated arguments, honoring `'...'` and
 * `"..."` quoting, `\`-escapes (inside double quotes and outside quotes),
 * and `#`, `//`, `/* ... */` comments (the last may span lines; unterminated
 * forms are reported as diagnostics rather than silently swallowing the
 * rest of the file).
 */
private fun tokenize(content: String, sourcePath: Path, diagnostics: MutableList<FilelistDiagnostic>): List<String> {
    val tokens = mutableListOf<String>()
    val sb = StringBuilder()
    var inToken = false
    var i = 0
    var line = 1
    val n = content.length

    fun flush() {
        if (inToken) {
            tokens += sb.toString()
            sb.clear()
            inToken = false
        }
    }

    while (i < n) {
        val c = content[i]
        when {
            c == '\n' -> {
                flush()
                line++
                i++
            }
            c == ' ' || c == '\t' || c == '\r' -> {
                flush()
                i++
            }
            // `#` is always a comment, even immediately after a pending
            // token; `//` and `/*` below are the opposite - only a comment
            // at a token boundary (CommandLine.cpp:239-268; user-manual:
            // "only if preceded by whitespace"), M5a 第 1 輪冷讀 item 4.
            c == '#' -> {
                flush()
                while (i < n && content[i] != '\n') i++
            }
            !inToken && c == '/' && i + 1 < n && content[i + 1] == '/' -> {
                i += 2
                while (i < n && content[i] != '\n') i++
            }
            !inToken && c == '/' && i + 1 < n && content[i + 1] == '*' -> {
                i += 2
                var closed = false
                while (i < n) {
                    if (content[i] == '\n') line++
                    if (content[i] == '*' && i + 1 < n && content[i + 1] == '/') {
                        i += 2
                        closed = true
                        break
                    }
                    i++
                }
                if (!closed) {
                    diagnostics += FilelistDiagnostic(sourcePath.toString(), line, "unterminated /* comment")
                }
            }
            // Single quotes: no escape processing at all - every character up
            // to the closing quote is taken literally, including backslashes
            // (CommandLine.cpp:302-311, M5a 第 1 輪冷讀 item 5).
            c == '\'' -> {
                inToken = true
                i++
                var closed = false
                while (i < n) {
                    val qc = content[i]
                    if (qc == '\'') {
                        closed = true
                        i++
                        break
                    }
                    if (qc == '\n') line++
                    sb.append(qc)
                    i++
                }
                if (!closed) {
                    diagnostics += FilelistDiagnostic(sourcePath.toString(), line, "unterminated ' quote")
                }
            }
            // Double quotes: only `\\` and `\"` are recognized escapes; any
            // other `\X` keeps its backslash rather than swallowing it
            // (CommandLine.cpp:313-330, M5a 第 1 輪冷讀 item 5).
            c == '"' -> {
                inToken = true
                i++
                var closed = false
                while (i < n) {
                    val qc = content[i]
                    if (qc == '"') {
                        closed = true
                        i++
                        break
                    }
                    if (qc == '\\' && i + 1 < n && (content[i + 1] == '\\' || content[i + 1] == '"')) {
                        sb.append(content[i + 1])
                        i += 2
                    } else {
                        if (qc == '\n') line++
                        sb.append(qc)
                        i++
                    }
                }
                if (!closed) {
                    diagnostics += FilelistDiagnostic(sourcePath.toString(), line, "unterminated \" quote")
                }
            }
            c == '\\' && i + 1 < n -> {
                inToken = true
                sb.append(content[i + 1])
                i += 2
            }
            else -> {
                inToken = true
                sb.append(c)
                i++
            }
        }
    }
    flush()
    return tokens
}
