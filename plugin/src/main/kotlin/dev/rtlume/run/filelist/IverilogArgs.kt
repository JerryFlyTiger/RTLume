package dev.rtlume.run.filelist

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Converts a parsed [Filelist] to the subset both slang and iverilog
 * understand (PLAN.md §4 M5a spec 3/3a, and the dialect table in the M5
 * 開工前偵察 2): `+incdir+`, `+define+`, `-y`, `+libext+`, `-v`, and
 * absolute source file paths. Never emits `-o` - the caller decides where
 * that goes.
 *
 * [IverilogArgs.lines] is **command-file content, not raw process argv**:
 * confirmed on the real local iverilog 13.0 binary that `+incdir+`/
 * `+define+` are only recognized when read from a file via `-f`/`-c` -
 * `iverilog +incdir+/abs/inc ...` as plain argv fails with `+incdir+/abs/inc:
 * No such file or directory` (its argv parser doesn't special-case
 * `+`-prefixed tokens at all and tries to open the whole thing as a source
 * file), while the identical token inside a `-c` file works. The reverse
 * also holds: `-I`/`-D` work as plain argv but fail to parse inside a
 * command file - matching the M5 survey table's "`.f` 裡寫 `-I` 解析失敗",
 * which describes command-file content, not argv. So [lines] must be
 * written to a file with [writeIverilogCommandFile] and passed to iverilog
 * as `iverilog -o <out> -c <thatfile>` (`-o` still comes first, per
 * PLAN.md's iverilog note that it must precede the source files - `-c`
 * supplies those).
 *
 * A path containing a newline can't be represented as one command-file
 * line: confirmed that iverilog's command-file reader treats each line as
 * a single token verbatim (an unquoted, unescaped space inside a path is
 * read as part of that one filename when the path is alone on its line -
 * no quoting or escaping syntax was found that iverilog accepts), so
 * there's no way to keep a literal newline inside one line. Such an entry
 * is dropped and reported via [IverilogArgs.diagnostics] instead of
 * emitting a line that would silently split into two.
 *
 * The same problem hits `+incdir+`/`+define+`/`+libext+` lines whenever
 * their *value* contains any whitespace, not just a newline (M5a 第 1 輪
 * 冷讀 item 3): confirmed on the real local iverilog 13.0 binary that
 * `+define+FOO=hello world` reads as the two tokens `+define+FOO=hello`
 * and `world`, the latter then failing as `world: No such file or
 * directory` - unlike `-y`/`-v`, whose value is *not* glued to a `+`-
 * prefix, so a space in those is fine as long as the path is alone on its
 * line (see the parser's own real-iverilog tests). Such an entry is
 * likewise dropped and reported via [IverilogArgs.diagnostics].
 */
data class IverilogArgs(val lines: List<String>, val diagnostics: List<FilelistDiagnostic>)

fun toIverilogArgs(filelist: Filelist): IverilogArgs {
    val lines = mutableListOf<String>()
    val diagnostics = mutableListOf<FilelistDiagnostic>()

    fun emit(vararg parts: String) {
        if (parts.any { it.contains('\n') || it.contains('\r') }) {
            diagnostics += FilelistDiagnostic(
                null,
                null,
                "path contains a newline, can't be represented as an iverilog command-file line: ${parts.joinToString(" ")}",
            )
            return
        }
        lines += parts
    }

    // `+incdir+`/`+define+`/`+libext+` are each a single `+`-prefixed
    // command-file token; any whitespace in the value would split into two
    // tokens there, unlike `-y`/`-v`'s path argument (see this file's KDoc).
    fun emitPlusToken(token: String) {
        if (token.any { it.isWhitespace() }) {
            diagnostics += FilelistDiagnostic(
                null,
                null,
                "value contains whitespace, can't be represented as a single iverilog command-file token: $token",
            )
            return
        }
        lines += token
    }

    filelist.incdirs.forEach { emitPlusToken("+incdir+$it") }
    filelist.defines.forEach { (name, value) ->
        emitPlusToken(if (value == null) "+define+$name" else "+define+$name=$value")
    }
    filelist.libdirs.forEach { emit("-y", it) }
    filelist.libexts.forEach { emitPlusToken("+libext+$it") }
    filelist.libfiles.forEach { emit("-v", it) }
    filelist.files.forEach { emit(it) }

    return IverilogArgs(lines, diagnostics)
}

/**
 * Writes [lines] to [out], one per line - the layout iverilog's `-f`/`-c`
 * command-file reader expects (see [toIverilogArgs]'s KDoc). Callers should
 * already have filtered out anything [toIverilogArgs] reported a
 * diagnostic for.
 */
fun writeIverilogCommandFile(lines: List<String>, out: Path) {
    Files.write(out, lines, StandardCharsets.UTF_8)
}
