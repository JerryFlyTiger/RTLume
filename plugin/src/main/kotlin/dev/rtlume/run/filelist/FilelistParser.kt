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
            val tokens = tokenize(content, absPath, env, diagnostics)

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

/**
 * Splits [content] into arguments the way slang's `CommandLine::tokenize`
 * does (CommandLine.cpp:227-334, `TokenBuilder` :187-225), including `$VAR`,
 * `$(VAR)` and `${VAR}` expansion *during* tokenizing (M19-A):
 *
 * - Outside quotes the expanded value is tokenized again (whitespace splits,
 *   quotes, escapes and comments apply; further `$` do not expand), continuing
 *   the token being built: `pre$V` with `V="x y"` gives `prex`, `y`. `$`
 *   itself never makes a token pending, so an empty value gives no argument.
 * - Inside double quotes the value is appended as-is and the token is pending
 *   (`"$EMPTY"` is an empty argument). Inside single quotes nothing expands.
 * - `\$` is a literal `$`; a `$` that ends the buffer is an ordinary char.
 * - Whitespace is space, `\t`, `\v`, `\f`, `\r`, `\n` and NUL. `#` always starts
 *   a comment; a double slash or slash-star only when no token is pending. Backslash before
 *   a newline (or at the end) is dropped.
 *
 * An undefined variable expands to empty and is reported (slang itself is
 * silent; reporting is deliberate). Unterminated quotes and block comments are reported
 * with their line; diagnostics inside an expanded value use the `$`'s line.
 */
private fun tokenize(
    content: String,
    sourcePath: Path,
    env: Map<String, String>,
    diagnostics: MutableList<FilelistDiagnostic>,
): List<String> = Tokenizer(sourcePath, env, diagnostics).also { it.run(content, true, null) }.finish()

private class Tokenizer(
    private val sourcePath: Path,
    private val env: Map<String, String>,
    private val diagnostics: MutableList<FilelistDiagnostic>,
) {
    private val tokens = mutableListOf<String>()
    private val sb = StringBuilder()
    private var pending = false
    private var line = 1

    fun finish(): List<String> {
        endToken()
        return tokens
    }

    private fun endToken() {
        if (pending) {
            tokens += sb.toString()
            sb.clear()
            pending = false
        }
    }

    private fun append(ch: Char) {
        pending = true
        sb.append(ch)
    }

    private fun append(s: String) {
        pending = true
        sb.append(s)
    }

    private fun isWhitespace(c: Char) =
        c == ' ' || c == '\t' || c == '\u000B' || c == '\u000C' || c == '\r' || c == '\n' || c == '\u0000'

    private fun isCIdChar(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

    private fun lookup(name: String): String = env[name] ?: run {
        diagnostics += FilelistDiagnostic(sourcePath.toString(), null, "undefined environment variable: $name")
        ""
    }

    /** OS::parseEnvVar (OS.cpp:372-406); [start] is the index just after the `$`. Returns value and next index. */
    private fun parseEnvVar(text: String, start: Int): Pair<String, Int> {
        val n = text.length
        var i = start
        val c = text[i++]
        if (c == '(' || c == '{') {
            val endDelim = if (c == '(') ')' else '}'
            val name = StringBuilder()
            while (i < n) {
                val d = text[i++]
                if (d == endDelim) return lookup(name.toString()) to i
                name.append(d)
            }
            return "$$c$name" to i
        }
        if (isCIdChar(c)) {
            val name = StringBuilder().append(c)
            while (i < n && isCIdChar(text[i])) name.append(text[i++])
            return lookup(name.toString()) to i
        }
        return "$$c" to i
    }

    /** [fixedLine] non-null means we are inside an expanded value: diagnostics use it and newlines are not counted. */
    fun run(text: String, expand: Boolean, fixedLine: Int?) {
        val n = text.length
        var i = 0
        fun diagLine() = fixedLine ?: line
        while (i < n) {
            var c = text[i++]
            if (isWhitespace(c)) {
                endToken()
                if (c == '\n' && fixedLine == null) line++
                continue
            }

            if (c == '#') {
                endToken()
                while (i < n && text[i] != '\n' && text[i] != '\r') i++
                continue
            }
            if (c == '/' && !pending && i < n) {
                if (text[i] == '/') {
                    endToken()
                    i++
                    while (i < n && text[i] != '\n' && text[i] != '\r') i++
                    continue
                } else if (text[i] == '*') {
                    endToken()
                    i++
                    var closed = false
                    while (i < n) {
                        c = text[i++]
                        if (c == '\n' && fixedLine == null) line++
                        if (c == '*' && i < n && text[i] == '/') {
                            i++
                            closed = true
                            break
                        }
                    }
                    if (!closed) {
                        diagnostics += FilelistDiagnostic(sourcePath.toString(), diagLine(), "unterminated /* comment")
                    }
                    continue
                }
            }

            if (c == '$' && expand && i < n) {
                val dollarLine = diagLine()
                val (value, next) = parseEnvVar(text, i)
                // parseEnvVar ate raw text; count its newlines (only `\n`, like every other line++).
                if (fixedLine == null) line += text.substring(i, next).count { it == '\n' }
                i = next
                run(value, false, dollarLine)
                continue
            }

            if (c == '\\') {
                if (i < n && text[i] != '\n' && text[i] != '\r') append(text[i++])
                continue
            }

            pending = true

            if (c == '\'') {
                var closed = false
                while (i < n) {
                    c = text[i++]
                    if (c == '\'') {
                        closed = true
                        break
                    }
                    if (c == '\n' && fixedLine == null) line++
                    append(c)
                }
                if (!closed) {
                    diagnostics += FilelistDiagnostic(sourcePath.toString(), diagLine(), "unterminated ' quote")
                }
                continue
            }

            if (c == '"') {
                var closed = false
                while (i < n) {
                    c = text[i++]
                    if (c == '"') {
                        closed = true
                        break
                    }
                    if (c == '\\' && i < n && (text[i] == '\\' || text[i] == '"')) c = text[i++]
                    if (c == '$' && expand && i < n) {
                        val (value, next) = parseEnvVar(text, i)
                        if (fixedLine == null) line += text.substring(i, next).count { it == '\n' }
                        i = next
                        append(value)
                    } else {
                        if (c == '\n' && fixedLine == null) line++
                        append(c)
                    }
                }
                if (!closed) {
                    diagnostics += FilelistDiagnostic(sourcePath.toString(), diagLine(), "unterminated \" quote")
                }
                continue
            }

            append(c)
        }
    }
}
