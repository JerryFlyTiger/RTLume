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

    // M19-A: `$VAR` is expanded inside tokenize, not after it. Slang line
    // numbers below refer to CommandLine.cpp (external/slang, 9d75946e0) and
    // OS.cpp unless noted.

    private fun filesOf(content: String, env: Map<String, String> = emptyMap()): Filelist =
        parser(mapOf("top.f" to content), env).parse(Paths.get("top.f"))

    @Test
    fun `T1 single quotes do not expand`() {
        // CommandLine.cpp:303-311 - single-quote loop has no `$` branch.
        assertEquals(listOf("/proj/\$FOO/a.sv"), filesOf("'\$FOO/a.sv'", mapOf("FOO" to "sub")).files)
    }

    @Test
    fun `T2 double quotes expand`() {
        // CommandLine.cpp:324-325.
        assertEquals(listOf("/proj/sub/a.sv"), filesOf("\"\$FOO/a.sv\"", mapOf("FOO" to "sub")).files)
    }

    @Test
    fun `T3 unquoted expansion is re-tokenized on whitespace`() {
        // CommandLine.cpp:274-287 - result goes through tokenize().
        assertEquals(
            listOf("/proj/a.sv", "/proj/b.sv"),
            filesOf("\$SRCS", mapOf("SRCS" to "a.sv b.sv")).files,
        )
    }

    @Test
    fun `T4 quoted expansion stays one argument`() {
        // CommandLine.cpp:324-325 appends the value without splitting.
        assertEquals(listOf("/proj/a b.sv"), filesOf("\"\$SRCS\"", mapOf("SRCS" to "a b.sv")).files)
    }

    @Test
    fun `T5 empty unquoted expansion yields no argument`() {
        // CommandLine.cpp:274-287 never calls setPending for `$`; an empty
        // value tokenizes to nothing. An empty-string arg would land in
        // `files` as "/proj" (resolveAgainst of ""), so `files` is the real
        // guard here. The `unknownArgs` assertion below is NOT a primary guard
        // (an empty token never lands there); see the `--timescale` test.
        val fl = filesOf("\$EMPTY a.sv", mapOf("EMPTY" to ""))
        assertEquals(listOf("/proj/a.sv"), fl.files)
        assertTrue(fl.unknownArgs.isEmpty())
    }

    @Test
    fun `T5b empty unquoted expansion before a flag does not disturb it`() {
        val fl = filesOf("\$EMPTY -x a.sv", mapOf("EMPTY" to ""))
        assertEquals(listOf("/proj/a.sv"), fl.files)
        assertEquals(listOf("-x"), fl.unknownArgs)
    }

    @Test
    fun `T5c empty expansion inside double quotes is an empty argument`() {
        // CommandLine.cpp:300 setPending on the opening quote.
        assertEquals(listOf("/proj"), filesOf("\"\$EMPTY\"", mapOf("EMPTY" to "")).files)
    }

    @Test
    fun `T6 backslash-escaped dollar is literal`() {
        // CommandLine.cpp:291-294 runs after the `$` check but the current
        // char is `\`, so the `$` is appended as the escaped character.
        assertEquals(listOf("/proj/\$FOO/a.sv"), filesOf("\\\$FOO/a.sv", mapOf("FOO" to "sub")).files)
    }

    @Test
    fun `T7 variable name may start with a digit`() {
        // OS.cpp:394 isValidCIdChar (alphanumeric or underscore).
        assertEquals(listOf("/proj/d/a.sv"), filesOf("\$1X/a.sv", mapOf("1X" to "d")).files)
    }

    @Test
    fun `T8 unclosed brace eats the rest of the buffer and is literal`() {
        // OS.cpp:382-392 collects to end of buffer (including the space) and
        // returns "${UNCLOSED a.sv"; the re-tokenize then splits on the space.
        val fl = filesOf("\${UNCLOSED a.sv")
        assertEquals(listOf("/proj/\${UNCLOSED", "/proj/a.sv"), fl.files)
        assertTrue(fl.diagnostics.isEmpty())
    }

    @Test
    fun `T9 expansion continues the pending token`() {
        // CommandLine.cpp:274-287 reuses the builder: `pre` + first word.
        assertEquals(listOf("/proj/prex", "/proj/y"), filesOf("pre\$V", mapOf("V" to "x y")).files)
    }

    @Test
    fun `T10 quotes inside the value take effect on re-tokenize`() {
        // CommandLine.cpp:284 recursive tokenize still handles quotes.
        assertEquals(listOf("/proj/a b.sv"), filesOf("\$V", mapOf("V" to "'a b.sv'")).files)
    }

    @Test
    fun `T11 expansion is not recursive`() {
        // CommandLine.cpp:282 newOptions.expandEnvVars = false.
        assertEquals(
            listOf("/proj/\$W"),
            filesOf("\$V", mapOf("V" to "\$W", "W" to "bad")).files,
        )
    }

    @Test
    fun `T12 backslash-newline is a line continuation`() {
        // CommandLine.cpp:292 - `\` before a newline is dropped, the newline
        // then separates arguments.
        assertEquals(listOf("/proj/a.sv", "/proj/b.sv"), filesOf("a.sv \\\nb.sv").files)
    }

    @Test
    fun `T12b backslash-newline directly after a token still splits`() {
        assertEquals(listOf("/proj/a.sv", "/proj/b.sv"), filesOf("a.sv\\\nb.sv").files)
    }

    @Test
    fun `T13 dollar as last character is literal`() {
        // CommandLine.cpp:274 requires ptr != end.
        assertEquals(listOf("/proj/a\$"), filesOf("a\$").files)
    }

    @Test
    fun `T14 comment inside expanded value applies`() {
        // CommandLine.cpp:243 `#` is a comment in the recursive tokenize too.
        assertEquals(listOf("/proj/a"), filesOf("\$V", mapOf("V" to "a#b")).files)
    }

    @Test
    fun `T15 dollar followed by non-name char returns dollar plus that char`() {
        // OS.cpp:402-404; the eaten char is re-tokenized (here a space).
        assertEquals(listOf("/proj/$", "/proj/a.sv"), filesOf("\$ a.sv").files)
    }

    @Test
    fun `T16 vertical tab and form feed separate arguments`() {
        // CharInfo.h:47-58 isWhitespace.
        assertEquals(listOf("/proj/a.sv", "/proj/b.sv", "/proj/c.sv"), filesOf("a.sv\u000Bb.sv\u000Cc.sv").files)
    }

    @Test
    fun `T17 undefined variable inside double quotes is still reported`() {
        // Regression guard only: the pre-M19 regex implementation also passes this.
        val fl = filesOf("\"x\$MISSING.sv\"")
        assertEquals(listOf("/proj/x.sv"), fl.files)
        assertTrue(fl.diagnostics.any { it.message.contains("MISSING") })
    }

    @Test
    fun `dash-D takes an expanded value`() {
        val fl = filesOf("-D \$DEFS", mapOf("DEFS" to "A=1"))
        assertEquals(mapOf("A" to "1"), fl.defines)
        assertTrue(fl.unknownArgs.isEmpty())
    }

    // --- M19-A fix round 1 -----------------------------------------------------

    private fun unterminated(fl: Filelist) = fl.diagnostics.filter { it.message.contains("unterminated") }

    @Test
    fun `F1 dollar eating a newline still counts the line`() {
        // parseEnvVar (OS.cpp:402-404) eats the `\n` after `$`; the tokenizer must still count it.
        val d = unterminated(filesOf("a\$\n'x")).single()
        assertEquals(2, d.line)
    }

    @Test
    fun `F1 dollar eating a newline before a double quote`() {
        val d = unterminated(filesOf("a.sv \$\nb.sv \"unterminated")).single()
        assertEquals(2, d.line)
    }

    @Test
    fun `F1 newline inside braced variable name is counted`() {
        val d = unterminated(filesOf("x \${A\nB} y\n'unt")).single()
        assertEquals(3, d.line)
    }

    @Test
    fun `F1 unterminated brace swallowing the rest reports the dollar line`() {
        // Spec 9: diagnostics inside an expanded value use the `$` line, even
        // though the swallowed text spans lines 1-3.
        val d = unterminated(filesOf("-I \${UNCLOSED\nfoo\n'unt")).single()
        assertEquals(1, d.line)
    }

    @Test
    fun `F1 newline eaten by dollar inside double quotes is counted`() {
        val d = unterminated(filesOf("\"a\$\n\"\n'x")).single()
        assertEquals(3, d.line)
    }

    @Test
    fun `F1 unterminated quote in expanded value reports the dollar line`() {
        val d = unterminated(filesOf("\n\n\$V", mapOf("V" to "'x"))).single()
        assertEquals(3, d.line)
    }

    // --- M19-A fix round 2 -----------------------------------------------------

    @Test
    fun `R2-1 newline inside block comment is counted`() {
        assertEquals(3, unterminated(filesOf("/* a\nb */\n'x")).single().line)
    }

    @Test
    fun `R2-1 newline inside single quotes is counted`() {
        assertEquals(3, unterminated(filesOf("'a\nb'\n\"x")).single().line)
    }

    @Test
    fun `R2-1 newline inside double quotes is counted`() {
        assertEquals(3, unterminated(filesOf("\"a\nb\"\n'x")).single().line)
    }

    @Test
    fun `R2-1 unterminated block comment reports its line`() {
        val d = unterminated(filesOf("a.sv\n/* x")).single()
        assertTrue(d.message.contains("/* comment"))
        assertEquals(2, d.line)
    }

    @Test
    fun `R2-2 newline in expanded block comment is not counted`() {
        assertEquals(2, unterminated(filesOf("\$V\n'x", mapOf("V" to "/*\n*/"))).single().line)
    }

    @Test
    fun `R2-2 newline in expanded single quotes is not counted`() {
        assertEquals(2, unterminated(filesOf("\$V\n\"x", mapOf("V" to "'a\nb'"))).single().line)
    }

    @Test
    fun `R2-2 newline in expanded double quotes is not counted`() {
        assertEquals(2, unterminated(filesOf("\$V\n'x", mapOf("V" to "\"a\nb\""))).single().line)
    }

    @Test
    fun `R2-2 newline in expanded whitespace is not counted`() {
        assertEquals(2, unterminated(filesOf("\$V\n'x", mapOf("V" to "a\nb"))).single().line)
    }

    @Test
    fun `R2-3 dollar inside double quotes of an expanded value is not expanded`() {
        val fl = filesOf("\$V", mapOf("V" to "\"\$W\"", "W" to "bad"))
        assertEquals(listOf("/proj/\$W"), fl.files)
    }

    @Test
    fun `R2-3 dollar as last char inside double quotes does not throw`() {
        val fl = filesOf("\"abc\$")
        assertEquals(listOf("/proj/abc\$"), fl.files)
        val d = unterminated(fl).single()
        assertEquals("unterminated \" quote", d.message)
        assertEquals(1, d.line)
    }

    @Test
    fun `R2-4 double slash comment ends at a bare CR`() {
        assertEquals(listOf("/proj/a", "/proj/b.sv"), filesOf("a // c\rb.sv").files)
    }

    @Test
    fun `R2-5 only LF counts as a line after dollar eats CRLF`() {
        assertEquals(2, unterminated(filesOf("a\$\r\n'x")).single().line)
    }

    @Test
    fun `R2-5 only LF counts as a line after dollar eats CRLF inside double quotes`() {
        assertEquals(3, unterminated(filesOf("\"a\$\r\n\"\n'x")).single().line)
    }

    @Test
    fun `R2-6 token made only of an escaped character is kept`() {
        assertEquals(listOf("/proj/a.sv", "/proj/#", "/proj/b.sv"), filesOf("a.sv \\# b.sv").files)
    }

    @Test
    fun `F2 empty quotes are empty arguments`() {
        // CommandLine.cpp:297-299 setPending on the opening quote.
        assertEquals(listOf("/proj"), filesOf("\"\"").files)
        assertEquals(listOf("/proj"), filesOf("''").files)
    }

    @Test
    fun `F2 dash-D with empty quotes defines the empty name`() {
        // addDefine("") stores key "" with a null value.
        // slang rejects an empty define name during preprocessing; this only pins
        // pass-through as-is, it is not the intended semantics.
        assertEquals(mapOf("" to null), filesOf("-D ''").defines)
    }

    @Test
    fun `F3 CRLF line continuation`() {
        assertEquals(listOf("/proj/a.sv", "/proj/b.sv"), filesOf("a.sv \\\r\nb.sv").files)
    }

    @Test
    fun `F3 trailing backslash at end of file is dropped`() {
        assertEquals(listOf("/proj/a.sv"), filesOf("a.sv \\").files)
    }

    @Test
    fun `F4 NUL and bare CR separate arguments`() {
        assertEquals(listOf("/proj/a.sv", "/proj/b.sv"), filesOf("a.sv\u0000b.sv").files)
        assertEquals(listOf("/proj/a.sv", "/proj/b.sv"), filesOf("a.sv\rb.sv").files)
    }

    @Test
    fun `F5 unterminated single quote message and line`() {
        val d = unterminated(filesOf("a.sv\n'x")).single()
        assertEquals("unterminated ' quote", d.message)
        assertEquals(2, d.line)
    }

    @Test
    fun `F5 unterminated double quote message and line`() {
        val d = unterminated(filesOf("a.sv\n\"x")).single()
        assertEquals("unterminated \" quote", d.message)
        assertEquals(2, d.line)
    }

    @Test
    fun `F6 variable names may be lowercase and contain underscore`() {
        assertEquals(listOf("/proj/sub/a.sv"), filesOf("\$my_var/a.sv", mapOf("my_var" to "sub")).files)
    }

    @Test
    fun `F7 backslash dollar inside double quotes is not an escape`() {
        // Only `\\` and `\"` escape inside double quotes; `\` stays, `$` expands.
        assertEquals(listOf("/proj/\\sub"), filesOf("\"\\\$FOO\"", mapOf("FOO" to "sub")).files)
    }

    @Test
    fun `F7 dollar quote eats the closing quote`() {
        // Spec 2: parseEnvVar eats the `"`, giving token `$"` and an unterminated quote.
        val fl = filesOf("\"\$\"")
        assertEquals(listOf("/proj/$\""), fl.files)
        val d = unterminated(fl).single()
        assertEquals("unterminated \" quote", d.message)
        assertEquals(1, d.line)
    }

    @Test
    fun `F7 expanded slash-slash continues the pending token`() {
        assertEquals(listOf("-Xpre//x"), filesOf("-Xpre\$V", mapOf("V" to "//x")).unknownArgs)
    }

    @Test
    fun `F7 unterminated paren variable swallows the rest`() {
        assertEquals(listOf("/proj/\$(UNCLOSED", "/proj/a.sv"), filesOf("\$(UNCLOSED a.sv").files)
    }

    @Test
    fun `F7 buffer ending in a lone slash`() {
        assertEquals(listOf("/proj/a.sv", "/"), filesOf("a.sv /").files)
    }

    @Test
    fun `F7 hash comment ends at a bare CR`() {
        assertEquals(listOf("/proj/a", "/proj/b.sv"), filesOf("a # c\rb.sv").files)
    }

    @Test
    fun `F8 empty expansion as a flag value does not create an empty value`() {
        // `$EMPTY` yields no argument, so `a.sv` becomes the value of `--timescale`.
        val fl = filesOf("--timescale \$EMPTY a.sv", mapOf("EMPTY" to ""))
        assertEquals(listOf("--timescale", "a.sv"), fl.unknownArgs)
        assertTrue(fl.files.isEmpty())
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
