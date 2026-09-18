package dev.rtlume.run.filelist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Plain-JUnit tests for [FilelistParser] (PLAN.md §4 M5a spec 4): pure
 * Kotlin, no PSI/platform fixture needed. Files are provided in-memory via
 * the injected `readFile` lookup - the [Path]s themselves never need to
 * exist on real disk, only their string form matters, which absolute Unix
 * paths give on both local (macOS) and CI (Linux). See
 * [RealIverilogFilelistTest] for the real-iverilog end-to-end case.
 */
class FilelistParserTest {

    private val cwd: Path = Paths.get("/proj")

    private fun parser(files: Map<String, String>, env: Map<String, String> = emptyMap()): FilelistParser {
        val abs = files.mapKeys { (k, _) -> cwd.resolve(k).normalize() }
        return FilelistParser(cwd, env) { p -> abs[p] }
    }

    // --- plain files -------------------------------------------------

    @Test
    fun `bare tokens become absolute file paths`() {
        val fl = parser(mapOf("top.f" to "a.sv b.sv")).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/a.sv", "/proj/b.sv"), fl.files)
        assertTrue(fl.diagnostics.isEmpty())
    }

    @Test
    fun `missing file is a diagnostic, not an exception`() {
        val fl = parser(emptyMap()).parse(Paths.get("top.f"))
        assertTrue(fl.diagnostics.any { it.message.contains("file not found") })
    }

    // --- -f (cwd-relative) vs -F (file-relative) nesting --------------

    @Test
    fun `-f nested filelist resolves relative to cwd, not the including file`() {
        val fl = parser(
            mapOf(
                "sub/top.f" to "-f other.f",
                // -f "other.f" must resolve against cwd (/proj), not sub/ (where top.f lives).
                "other.f" to "cwd_relative.sv",
            ),
        ).parse(Paths.get("sub/top.f"))
        assertEquals(listOf("/proj/cwd_relative.sv"), fl.files)
    }

    @Test
    fun `-F nested filelist resolves relative to the including file's directory`() {
        // top.f itself lives at cwd, so its own path and -F's own path
        // argument both resolve the same way here (M5a 第 2 輪冷讀 item 2:
        // -F's own path resolves against currentCwd, which starts at cwd -
        // this test's point is the *push*: once inside sub/other.f, bare
        // content resolves against sub/, not cwd).
        val fl = parser(
            mapOf(
                "top.f" to "-F sub/other.f",
                "sub/other.f" to "file_relative.sv",
            ),
        ).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/sub/file_relative.sv"), fl.files)
    }

    @Test
    fun `bare content inside a -f-included file resolves against cwd, not the -f file's own directory`() {
        // M5a 第 1 輪冷讀 item 2's key test: top.f at /proj with `-f sub/list.f`,
        // and sub/list.f containing bare `foo.sv`, must resolve to
        // /proj/foo.sv - -f never changes the "current cwd" content resolves
        // against (Driver.cpp:568-598), unlike -F.
        val fl = parser(
            mapOf(
                "top.f" to "-f sub/list.f",
                "sub/list.f" to "foo.sv",
            ),
        ).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/foo.sv"), fl.files)
    }

    @Test
    fun `a -f nested under a -F resolves relative to the outer -F file's directory, not cwd`() {
        // -F pushes "current cwd" to its own directory; a nested -f inside
        // that -F'd file inherits that pushed value, not the original cwd.
        val fl = parser(
            mapOf(
                "top.f" to "-F sub/outer.f",
                "sub/outer.f" to "-f nested.f",
                "sub/nested.f" to "bar.sv",
            ),
        ).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/sub/bar.sv"), fl.files)
    }

    @Test
    fun `nested files contribute to the same flat filelist`() {
        val fl = parser(
            mapOf(
                "top.f" to "a.sv -f nested.f b.sv",
                "nested.f" to "n.sv",
            ),
        ).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/a.sv", "/proj/n.sv", "/proj/b.sv"), fl.files)
    }

    // --- cycle detection ------------------------------------------------

    @Test
    fun `include cycle is reported and does not recurse forever`() {
        val fl = parser(
            mapOf(
                "a.f" to "-f b.f",
                "b.f" to "-f a.f",
            ),
        ).parse(Paths.get("a.f"))
        assertTrue(fl.diagnostics.any { it.message.contains("cyclic") })
    }

    @Test
    fun `a file included twice non-cyclically is not flagged`() {
        // diamond: top -f a.f -f shared.f ; a.f -f shared.f -- not a cycle,
        // just the same leaf reached twice.
        val fl = parser(
            mapOf(
                "top.f" to "-f a.f -f shared.f",
                "a.f" to "-f shared.f",
                "shared.f" to "shared.sv",
            ),
        ).parse(Paths.get("top.f"))
        assertTrue(fl.diagnostics.none { it.message.contains("cyclic") })
        // M5a 第 1 輪冷讀 item 1: real iverilog rejects a module declared
        // twice, so a diamond include must be de-duplicated, not reported
        // twice - see RealIverilogFilelistTest for the real-compiler proof.
        assertEquals(listOf("/proj/shared.sv"), fl.files)
    }

    @Test
    fun `a duplicated -I, -y and -v entry is also de-duplicated, keeping the first occurrence`() {
        val fl = parser(
            mapOf(
                "top.f" to "-I inc -y libdir -v lib.sv -f a.f",
                "a.f" to "-I inc -y libdir -v lib.sv",
            ),
        ).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/inc"), fl.incdirs)
        assertEquals(listOf("/proj/libdir"), fl.libdirs)
        assertEquals(listOf("/proj/lib.sv"), fl.libfiles)
    }

    // --- include dirs ---------------------------------------------------

    @Test
    fun `-I with space and -I concatenated both add an incdir`() {
        val fl = parser(mapOf("top.f" to "-I inc1 -Iinc2")).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/inc1", "/proj/inc2"), fl.incdirs)
    }

    @Test
    fun `+incdir+a+b adds multiple incdirs from one token`() {
        val fl = parser(mapOf("top.f" to "+incdir+inc1+inc2")).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/inc1", "/proj/inc2"), fl.incdirs)
    }

    @Test
    fun `-I comma-separates multiple values, same as --include-directory and -I=value`() {
        // M5a 第 1 輪冷讀 items 6, 7, 8.
        val fl = parser(
            mapOf("top.f" to "-I a,b --include-directory c,d -Ie -I=f"),
        ).parse(Paths.get("top.f"))
        assertEquals(
            listOf("/proj/a", "/proj/b", "/proj/c", "/proj/d", "/proj/e", "/proj/f"),
            fl.incdirs,
        )
    }

    @Test
    fun `+incdir+ segments are also comma-split`() {
        val fl = parser(mapOf("top.f" to "+incdir+a,b+c")).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/a", "/proj/b", "/proj/c"), fl.incdirs)
    }

    // --- defines ---------------------------------------------------------

    @Test
    fun `-D name, -Dname=value and +define+ forms all populate defines`() {
        val fl = parser(mapOf("top.f" to "-D FOO -DBAR=1 +define+BAZ+QUX=2")).parse(Paths.get("top.f"))
        assertEquals(
            mapOf("FOO" to null, "BAR" to "1", "BAZ" to null, "QUX" to "2"),
            fl.defines,
        )
    }

    @Test
    fun `--define-macro and --define-macro=value behave like -D`() {
        val fl = parser(mapOf("top.f" to "--define-macro FOO --define-macro=BAR=1")).parse(Paths.get("top.f"))
        assertEquals(mapOf("FOO" to null, "BAR" to "1"), fl.defines)
    }

    // --- libraries ---------------------------------------------------------

    @Test
    fun `-y, -Y, +libext+ and -v populate their respective lists`() {
        val fl = parser(mapOf("top.f" to "-y libdir -Y .v +libext+.sv+.svh -v lib.sv")).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/libdir"), fl.libdirs)
        assertEquals(listOf(".v", ".sv", ".svh"), fl.libexts)
        assertEquals(listOf("/proj/lib.sv"), fl.libfiles)
    }

    @Test
    fun `-y, -Y and -v comma-separate multiple values, same as their long aliases`() {
        // M5a 第 1 輪冷讀 items 6, 7.
        val fl = parser(
            mapOf("top.f" to "-y a,b --libdir c -Y .v,.sv --libext .svh -v x.sv,y.sv --libfile z.sv"),
        ).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/a", "/proj/b", "/proj/c"), fl.libdirs)
        assertEquals(listOf(".v", ".sv", ".svh"), fl.libexts)
        assertEquals(listOf("/proj/x.sv", "/proj/y.sv", "/proj/z.sv"), fl.libfiles)
    }

    // --- comments ---------------------------------------------------------

    @Test
    fun `hash and slash-slash comments run to end of line`() {
        val fl = parser(
            mapOf(
                "top.f" to """
                    a.sv # trailing hash comment b.sv
                    c.sv // trailing slash comment d.sv
                """.trimIndent(),
            ),
        ).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/a.sv", "/proj/c.sv"), fl.files)
    }

    @Test
    fun `block comment can span multiple lines and mid-token`() {
        val fl = parser(
            mapOf("top.f" to "a.sv /* skip\nthis whole\nblock */ b.sv"),
        ).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/a.sv", "/proj/b.sv"), fl.files)
    }

    @Test
    fun `unterminated block comment is a diagnostic`() {
        val fl = parser(mapOf("top.f" to "a.sv /* never closed")).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/a.sv"), fl.files)
        assertTrue(fl.diagnostics.any { it.message.contains("unterminated") })
    }

    @Test
    fun `slash-slash and slash-star are only comments at a token boundary, unlike hash`() {
        // M5a 第 1 輪冷讀 item 4: `//`/`/*` only start a comment when not in
        // the middle of a token already being built; `#` always applies.
        // Uses -D (its value is never path-resolved) so the assertion isn't
        // muddied by java.nio.file.Path collapsing literal `//` in a string.
        val fl = parser(
            mapOf("top.f" to "-Da//not-a-comment -Db/*not-a-comment-either*/end -Dc#always-a-comment"),
        ).parse(Paths.get("top.f"))
        assertEquals(
            mapOf("a//not-a-comment" to null, "b/*not-a-comment-either*/end" to null, "c" to null),
            fl.defines,
        )
    }

    // --- quotes and escapes ------------------------------------------------

    @Test
    fun `double-quoted path with an embedded space is one token`() {
        val fl = parser(mapOf("top.f" to "\"a file.sv\"")).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/a file.sv"), fl.files)
    }

    @Test
    fun `single-quoted path with an embedded space is one token`() {
        val fl = parser(mapOf("top.f" to "'a file.sv'")).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/a file.sv"), fl.files)
    }

    @Test
    fun `backslash-escaped space outside quotes is one token`() {
        val fl = parser(mapOf("top.f" to "a\\ file.sv")).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/a file.sv"), fl.files)
    }

    @Test
    fun `backslash-escaped quote inside a quoted string is literal`() {
        val fl = parser(mapOf("top.f" to "\"a \\\"quoted\\\" file.sv\"")).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/a \"quoted\" file.sv"), fl.files)
    }

    @Test
    fun `single quotes do not process backslash escapes at all`() {
        // M5a 第 1 輪冷讀 item 5: unlike double quotes, a backslash inside
        // single quotes is kept literally, not treated as an escape.
        val fl = parser(mapOf("top.f" to "'a\\ file.sv'")).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/a\\ file.sv"), fl.files)
    }

    @Test
    fun `a backslash before a non-escapable character inside double quotes keeps the backslash`() {
        // M5a 第 1 輪冷讀 item 5: only \\ and \" are recognized escapes
        // inside double quotes; \n here is a literal backslash then 'n', not
        // a newline or an unescaped 'n'.
        val fl = parser(mapOf("top.f" to "\"a\\nb.sv\"")).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/a\\nb.sv"), fl.files)
    }

    // --- environment variables ------------------------------------------------

    @Test
    fun `all three environment variable forms are substituted`() {
        val fl = parser(
            mapOf("top.f" to "\$FOO/a.sv \$(FOO)/b.sv \${FOO}/c.sv"),
            env = mapOf("FOO" to "sub"),
        ).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/sub/a.sv", "/proj/sub/b.sv", "/proj/sub/c.sv"), fl.files)
    }

    @Test
    fun `undefined environment variable is a diagnostic`() {
        val fl = parser(mapOf("top.f" to "\$MISSING/a.sv")).parse(Paths.get("top.f"))
        assertTrue(fl.diagnostics.any { it.message.contains("MISSING") })
    }

    @Test
    fun `dollar-paren and dollar-brace variable names are not restricted to identifier characters`() {
        // M5a 第 1 輪冷讀 item 9: `${...}`/`$(...)` collect any character up
        // to the matching close delimiter, unlike bare `$VAR` (OS.cpp:378-393).
        val fl = parser(
            mapOf("top.f" to "\${FOO.BAR}/a.sv \$(FOO-BAZ)/b.sv"),
            env = mapOf("FOO.BAR" to "x", "FOO-BAZ" to "y"),
        ).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/x/a.sv", "/proj/y/b.sv"), fl.files)
    }

    // --- unknown / slang-only args ------------------------------------------------

    @Test
    fun `unrecognized args are collected, not thrown`() {
        val fl = parser(mapOf("top.f" to "--timescale=1ns/1ps a.sv")).parse(Paths.get("top.f"))
        assertEquals(listOf("--timescale=1ns/1ps"), fl.unknownArgs)
        assertEquals(listOf("/proj/a.sv"), fl.files)
    }

    @Test
    fun `a value-consuming unknown flag consumes the next token instead of leaking it into files`() {
        // M5a 第 1 輪冷讀 item 7: `1ns/1ps` after `--timescale` must not be
        // added to `files` as if it were a source file.
        val fl = parser(mapOf("top.f" to "-U FOO --timescale 1ns/1ps a.sv")).parse(Paths.get("top.f"))
        assertEquals(listOf("-U", "FOO", "--timescale", "1ns/1ps"), fl.unknownArgs)
        assertEquals(listOf("/proj/a.sv"), fl.files)
    }

    @Test
    fun `slang-only flags --single-unit and --top are recognized and ignored`() {
        val fl = parser(mapOf("top.f" to "--single-unit --top mytop a.sv")).parse(Paths.get("top.f"))
        assertTrue(fl.unknownArgs.isEmpty())
        assertEquals(listOf("/proj/a.sv"), fl.files)
    }

    // --- state isolation between parse() calls --------------------------

    @Test
    fun `calling parse twice on the same parser instance starts from a clean state each time`() {
        // M5a 第 2 輪冷讀 item 1: the accumulating fields must not leak
        // across separate parse() calls on the same FilelistParser instance.
        val p = parser(mapOf("a.f" to "-I ia -D DA a.sv", "b.f" to "-I ib -D DB b.sv"))
        p.parse(Paths.get("a.f"))
        val fl2 = p.parse(Paths.get("b.f"))
        assertEquals(listOf("/proj/ib"), fl2.incdirs)
        assertEquals(mapOf("DB" to null), fl2.defines)
        assertEquals(listOf("/proj/b.sv"), fl2.files)
    }

    // --- -F's own path is cwd-relative, not the enclosing file's dir ----

    @Test
    fun `-F's own path argument resolves against currentCwd, not the enclosing file's directory`() {
        // M5a 第 2 輪冷讀 item 2, against Driver.cpp:548-557 and
        // text/Glob.cpp:230-260: -F's pattern is globbed with an empty base
        // path, which resolves against the process's actual cwd - and -f
        // never changes that - not against the directory of the file that
        // contains the -F line.
        val fl = parser(
            mapOf(
                "top.f" to "-f sub/mid.f",
                "sub/mid.f" to "-F other.f",
                "other.f" to "top_level.sv",
            ),
        ).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/top_level.sv"), fl.files)
    }

    // --- unknown / slang-only args, continued ----------------------------

    @Test
    fun `--suppress-warnings and --suppress-macro-warnings consume their value like other unknown flags`() {
        // M5a 第 2 輪冷讀 item 3 (Driver.cpp:429-450).
        val fl = parser(
            mapOf("top.f" to "--suppress-warnings foo --suppress-macro-warnings bar a.sv"),
        ).parse(Paths.get("top.f"))
        assertEquals(
            listOf("--suppress-warnings", "foo", "--suppress-macro-warnings", "bar"),
            fl.unknownArgs,
        )
        assertEquals(listOf("/proj/a.sv"), fl.files)
    }

    @Test
    fun `-y, -Y and -v also support the concatenated and equals-sign spellings, like -I and -D`() {
        // M5a 第 2 輪冷讀 item 4 (CommandLine.cpp:482-508,755-779:
        // tryGroupOrPrefix handles -yvalue / -y=value uniformly for every
        // single-char value-taking option, not just -I/-D).
        val fl = parser(mapOf("top.f" to "-ylibdir -Y=.v -vlib.sv")).parse(Paths.get("top.f"))
        assertEquals(listOf("/proj/libdir"), fl.libdirs)
        assertEquals(listOf(".v"), fl.libexts)
        assertEquals(listOf("/proj/lib.sv"), fl.libfiles)
    }

    @Test
    fun `-C is reported as unsupported instead of silently dropping the unit listing's content`() {
        // M5a 第 2 輪冷讀 item 5: -C is a different thing from -f/-F (a unit
        // listing file with restricted syntax, Driver.cpp:157-164,1408-1410)
        // that this parser does not implement; it must not silently swallow
        // the value with no diagnostic and no explanation of what was skipped.
        val fl = parser(mapOf("top.f" to "-C units.f a.sv")).parse(Paths.get("top.f"))
        assertTrue(fl.diagnostics.any { it.message.contains("-C") })
        assertEquals(listOf("/proj/a.sv"), fl.files)
    }

    // --- toIverilogArgs ------------------------------------------------

    @Test
    fun `toIverilogArgs emits only the common subset, never -o`() {
        val fl = parser(
            mapOf(
                "top.f" to "-I inc -D FOO=1 -y libdir -Y .v -v lib.sv a.sv",
            ),
        ).parse(Paths.get("top.f"))
        val args = toIverilogArgs(fl)
        assertEquals(
            listOf("+incdir+/proj/inc", "+define+FOO=1", "-y", "/proj/libdir", "+libext+.v", "-v", "/proj/lib.sv", "/proj/a.sv"),
            args.lines,
        )
        assertTrue(args.diagnostics.isEmpty())
        assertTrue("-o" !in args.lines)
    }

    @Test
    fun `toIverilogArgs emits a valueless define without a trailing equals`() {
        val fl = parser(mapOf("top.f" to "-D FOO")).parse(Paths.get("top.f"))
        assertEquals(listOf("+define+FOO"), toIverilogArgs(fl).lines)
    }

    @Test
    fun `toIverilogArgs reports a diagnostic instead of a broken line for a newline in a path`() {
        // A `.f` file itself cannot contain a raw newline inside one token (the
        // tokenizer's own line-oriented comment/quote handling would split it),
        // so this exercises the guard directly against a hand-built Filelist
        // rather than through the parser.
        val fl = Filelist(
            files = listOf("/proj/a\nb.sv"),
            incdirs = emptyList(),
            defines = emptyMap(),
            libdirs = emptyList(),
            libexts = emptyList(),
            libfiles = emptyList(),
            unknownArgs = emptyList(),
            diagnostics = emptyList(),
        )
        val args = toIverilogArgs(fl)
        assertTrue(args.lines.isEmpty())
        assertTrue(args.diagnostics.any { it.message.contains("newline") })
    }

    @Test
    fun `no diagnostics leaves diagnostics empty, not null`() {
        val fl = parser(mapOf("top.f" to "a.sv")).parse(Paths.get("top.f"))
        assertTrue(fl.diagnostics.isEmpty())
    }
}
