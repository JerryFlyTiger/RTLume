package dev.rtlume.run.yosys

import dev.rtlume.run.filelist.Filelist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

/** Pure tests for [yosysInvocation] and [yosysReadCommand]. The quoting rules come from running yosys 0.70+post (see the KDoc of [yosysReadCommand]). */
class RtlumeYosysArgsTest {

    private fun filelist(
        files: List<String> = listOf("/p/a.sv"),
        incdirs: List<String> = emptyList(),
        defines: Map<String, String?> = emptyMap(),
        libdirs: List<String> = emptyList(),
        libexts: List<String> = emptyList(),
        libfiles: List<String> = emptyList(),
        unknownArgs: List<String> = emptyList(),
    ) = Filelist(files, incdirs, defines, libdirs, libexts, libfiles, unknownArgs, emptyList())

    private fun invoke(
        filelist: Filelist,
        top: String?,
        workingDirectory: String = "/w",
        canonicalize: (Path) -> Path = { it },
    ) = yosysInvocation(filelist, top, Path.of(workingDirectory), canonicalize)

    private fun cmds(inv: YosysInvocation): List<String> {
        assertEquals(listOf("-Q", "-T"), inv.args.take(2))
        val rest = inv.args.drop(2)
        assertEquals(List(4) { "-p" }, rest.filterIndexed { i, _ -> i % 2 == 0 })
        return rest.filterIndexed { i, _ -> i % 2 == 1 }
    }

    @Test
    fun withTop() {
        val inv = invoke(filelist(), "top")
        assertEquals(
            listOf("read_verilog -sv \"/p/a.sv\"", "hierarchy -check -top top", "synth", "stat"),
            cmds(inv),
        )
        assertTrue(inv.notes.isEmpty())
        assertTrue(inv.errors.isEmpty())
    }

    @Test
    fun blankOrNullTopUsesAutoTop() {
        for (top in listOf(null, "", "  ")) {
            assertEquals("hierarchy -check -auto-top", cmds(invoke(filelist(), top))[1])
        }
    }

    @Test
    fun topIsTrimmed() {
        assertEquals("hierarchy -check -top t1", cmds(invoke(filelist(), " t1 "))[1])
    }

    @Test
    fun badTopIsError() {
        val inv = invoke(filelist(), "a b; c")
        assertEquals(1, inv.errors.size)
        assertTrue(inv.errors[0], "a b; c" in inv.errors[0])
    }

    @Test
    fun definesWithAndWithoutValue() {
        val inv = invoke(filelist(defines = linkedMapOf("A" to null, "B" to "2", "C" to "")), null)
        assertEquals("read_verilog -sv -DA -DB=2 -DC= \"/p/a.sv\"", cmds(inv)[0])
    }

    @Test
    fun emptyDefineNameIsNotePlusNoOutput() {
        val inv = invoke(filelist(defines = linkedMapOf("" to null, "A" to null)), null)
        assertEquals("read_verilog -sv -DA \"/p/a.sv\"", cmds(inv)[0])
        assertEquals(1, inv.notes.size)
        assertTrue(inv.notes[0], "empty name" in inv.notes[0])
        assertTrue(inv.errors.isEmpty())
    }

    @Test
    fun incdirsComeAfterDefinesAndBeforeFilesAndAreNotQuoted() {
        val inv = invoke(filelist(incdirs = listOf("/i/one", "/i/two"), defines = mapOf("X" to "1")), null)
        assertEquals("read_verilog -sv -DX=1 -I/i/one -I/i/two \"/p/a.sv\"", cmds(inv)[0])
    }

    @Test
    fun noParentDirectoryIncludesAreAdded() {
        // yosys finds an include next to the including file by itself (measured), unlike verilator.
        val inv = invoke(filelist(files = listOf("/p/a.sv", "/q/b.sv")), null)
        assertEquals("read_verilog -sv \"/p/a.sv\" \"/q/b.sv\"", cmds(inv)[0])
    }

    @Test
    fun libfilesFollowFilesInOrder() {
        val inv = invoke(
            filelist(files = listOf("/p/b.sv", "/p/a.sv"), libfiles = listOf("/l/z.v", "/l/y.v")),
            null,
        )
        assertEquals("read_verilog -sv \"/p/b.sv\" \"/p/a.sv\" \"/l/z.v\" \"/l/y.v\"", cmds(inv)[0])
    }

    @Test
    fun libdirsLibextsAndUnknownArgsBecomeNotes() {
        val inv = invoke(
            filelist(libdirs = listOf("/lib1", "/lib2"), libexts = listOf(".v", ".sv"), unknownArgs = listOf("-foo", "+bar")),
            null,
        )
        assertEquals("read_verilog -sv \"/p/a.sv\"", cmds(inv)[0])
        assertEquals(3, inv.notes.size)
        assertTrue(inv.notes[0], "/lib1" in inv.notes[0] && "/lib2" in inv.notes[0])
        assertTrue(inv.notes[1], ".v" in inv.notes[1] && ".sv" in inv.notes[1])
        assertTrue(inv.notes[2], "-foo +bar" in inv.notes[2])
        assertTrue(inv.errors.isEmpty())
    }

    @Test
    fun pathWithSpaceSemicolonDollarHashIsQuotedAsIs() {
        val p = "/my proj/a;b/\$x#y.sv"
        val inv = invoke(filelist(files = listOf(p)), null)
        assertEquals("read_verilog -sv \"$p\"", cmds(inv)[0])
        assertTrue(inv.errors.isEmpty())
    }

    @Test
    fun doubleQuoteInPathIsEscaped() {
        val inv = invoke(filelist(files = listOf("/p/qu\"ote/a.sv")), null)
        assertEquals("read_verilog -sv \"/p/qu\\\"ote/a.sv\"", cmds(inv)[0])
        assertTrue(inv.errors.isEmpty())
    }

    @Test
    fun trailingBackslashOrNewlineInPathIsErrorAndPathIsDropped() {
        for (bad in listOf("/p/b\\", "/p/a\nb.sv", "/p/a\rb.sv")) {
            val inv = invoke(filelist(files = listOf("/p/ok.sv", bad)), null)
            assertEquals(1, inv.errors.size)
            assertTrue(inv.errors[0], inv.errors[0].contains("cannot be passed to yosys"))
            assertEquals("read_verilog -sv \"/p/ok.sv\"", cmds(inv)[0])
        }
    }

    @Test
    fun incdirWithSpaceIsError() {
        val inv = invoke(filelist(incdirs = listOf("/my proj/inc", "/ok")), null)
        assertEquals(1, inv.errors.size)
        assertTrue(inv.errors[0], "/my proj/inc" in inv.errors[0] && "space" in inv.errors[0])
        assertEquals("read_verilog -sv -I/ok \"/p/a.sv\"", cmds(inv)[0])
    }

    @Test
    fun incdirWithSemicolonOrQuoteIsError() {
        for (bad in listOf("/a;b", "/a\"b")) {
            val inv = invoke(filelist(incdirs = listOf(bad)), null)
            assertEquals(bad, 1, inv.errors.size)
            assertEquals(bad, "read_verilog -sv \"/p/a.sv\"", cmds(inv)[0])
        }
    }

    @Test
    fun incdirWithDollarHashQuoteCharIsFine() {
        val inv = invoke(filelist(incdirs = listOf("/a\$b", "/c#d", "/e'f")), null)
        assertTrue(inv.errors.isEmpty())
        assertEquals("read_verilog -sv -I/a\$b -I/c#d -I/e'f \"/p/a.sv\"", cmds(inv)[0])
    }

    @Test
    fun defineValueWithSpaceQuoteSemicolonBackslashIsError() {
        for (v in listOf("a b", "a\"b", "a;b", "a\\b", "a\tb")) {
            val inv = invoke(filelist(defines = mapOf("V" to v)), null)
            assertEquals(v, 1, inv.errors.size)
            assertTrue(inv.errors[0], "-DV=" in inv.errors[0])
            assertEquals(v, "read_verilog -sv \"/p/a.sv\"", cmds(inv)[0])
        }
    }

    @Test
    fun defineValueWithSafePunctuationIsKept() {
        val inv = invoke(filelist(defines = mapOf("V" to "(1+2)*3", "W" to "a\$b", "S" to "it's")), null)
        assertTrue(inv.errors.isEmpty())
        assertEquals("read_verilog -sv -DV=(1+2)*3 -DW=a\$b -DS=it's \"/p/a.sv\"", cmds(inv)[0])
    }

    @Test
    fun noSourceFilesIsError() {
        val inv = invoke(filelist(files = emptyList()), null)
        assertEquals(1, inv.errors.size)
        assertTrue(inv.errors[0], "No source files" in inv.errors[0])
    }

    @Test
    fun errorsAccumulate() {
        val inv = invoke(filelist(incdirs = listOf("/a b"), files = listOf("/p/x\\")), "t t")
        assertEquals(3, inv.errors.size)
    }

    // ---- incdir relative to the working directory ----

    @Test
    fun incdirWithSpaceUnderWorkingDirectoryIsWrittenRelative() {
        val inv = invoke(filelist(incdirs = listOf("/my w/rtl/inc")), null, workingDirectory = "/my w")
        assertTrue(inv.errors.toString(), inv.errors.isEmpty())
        assertEquals("read_verilog -sv -Irtl/inc \"/p/a.sv\"", cmds(inv)[0])
    }

    @Test
    fun incdirEqualToWorkingDirectoryIsDot() {
        val inv = invoke(filelist(incdirs = listOf("/my w")), null, workingDirectory = "/my w")
        assertTrue(inv.errors.toString(), inv.errors.isEmpty())
        assertEquals("read_verilog -sv -I. \"/p/a.sv\"", cmds(inv)[0])
    }

    @Test
    fun incdirOutsideWorkingDirectoryWithSpaceIsError() {
        for (dir in listOf("/other dir/inc", "/w2/a b")) {
            val inv = invoke(filelist(incdirs = listOf(dir)), null, workingDirectory = "/w")
            assertEquals(dir, 1, inv.errors.size)
            assertTrue(inv.errors[0], dir in inv.errors[0])
            assertEquals("read_verilog -sv \"/p/a.sv\"", cmds(inv)[0])
        }
    }

    @Test
    fun incdirIsRelativeOnlyAfterCanonicalize() {
        val canon: (Path) -> Path = { Path.of(it.toString().replaceFirst("^/tmp".toRegex(), "/private/tmp")) }
        val inv = invoke(filelist(incdirs = listOf("/private/tmp/w w/inc")), null, workingDirectory = "/tmp/w w", canonicalize = canon)
        assertTrue(inv.errors.toString(), inv.errors.isEmpty())
        assertEquals("read_verilog -sv -Iinc \"/p/a.sv\"", cmds(inv)[0])
        // without the canonicalizer the two spellings do not match
        assertEquals(1, invoke(filelist(incdirs = listOf("/private/tmp/w w/inc")), null, workingDirectory = "/tmp/w w").errors.size)
    }

    @Test
    fun canonicalizeIsNotUsedWhenLiteralMatchWorks() {
        val inv = invoke(
            filelist(incdirs = listOf("/w w/inc")), null, workingDirectory = "/w w",
            canonicalize = { throw AssertionError("not needed") },
        )
        assertEquals("read_verilog -sv -Iinc \"/p/a.sv\"", cmds(inv)[0])
    }

    @Test
    fun canonicalizeFailureMeansError() {
        val inv = invoke(
            filelist(incdirs = listOf("/x/a b")), null, workingDirectory = "/w",
            canonicalize = { throw java.io.IOException("boom") },
        )
        assertEquals(1, inv.errors.size)
    }

    @Test
    fun remainderWithSpaceIsStillCheckedAndNamesTheAbsolutePath() {
        for (dir in listOf("/w/rtl/inc;dir", "/w/in\"c", "/w/rtl/inc dir", "/w w/rtl/inc dir")) {
            val inv = invoke(filelist(incdirs = listOf(dir)), null, workingDirectory = if (dir.startsWith("/w w")) "/w w" else "/w")
            assertEquals(dir, 1, inv.errors.size)
            assertTrue(inv.errors[0], dir in inv.errors[0])
            assertEquals("read_verilog -sv \"/p/a.sv\"", cmds(inv)[0])
        }
    }

    @Test
    fun safeAbsoluteIncdirStaysAbsolute() {
        val inv = invoke(filelist(incdirs = listOf("/w/inc", "/w")), null, workingDirectory = "/w")
        assertEquals("read_verilog -sv -I/w/inc -I/w \"/p/a.sv\"", cmds(inv)[0])
    }

    @Test
    fun relativeWorkingDirectoryIsNotUsedToRelativize() {
        for (wd in listOf(".", "w w", "")) {
            // a canonicalizer that would turn the relative directory into an absolute one must not matter
            val inv = invoke(
                filelist(incdirs = listOf("/w w/a")), null, workingDirectory = wd,
                canonicalize = { if (it.isAbsolute) it else Path.of("/").resolve(it) },
            )
            assertEquals(wd, 1, inv.errors.size)
        }
    }

    @Test
    fun stringPrefixIsNotPathPrefix() {
        // the unsafe space is in the shared part, so a wrong "../w2" would pass the later check
        val inv = invoke(filelist(incdirs = listOf("/a b/w2")), null, workingDirectory = "/a b/w")
        assertEquals(1, inv.errors.size)
        assertEquals("read_verilog -sv \"/p/a.sv\"", cmds(inv)[0])
    }

    @Test
    fun relativeFormNeverContainsDotDot() {
        val inv = invoke(filelist(incdirs = listOf("/a b/w/../x")), null, workingDirectory = "/a b/w")
        assertEquals(1, inv.errors.size)
        assertEquals("read_verilog -sv \"/p/a.sv\"", cmds(inv)[0])
    }

    // ---- quoted path rules ----

    @Test
    fun doubleQuoteFollowedBySpaceInPathIsError() {
        val inv = invoke(filelist(files = listOf("/p/ok.sv", "/p/a\" b/x.sv")), null)
        assertEquals(1, inv.errors.size)
        assertEquals("read_verilog -sv \"/p/ok.sv\"", cmds(inv)[0])
        val ok = invoke(filelist(files = listOf("/p/a\"b/x.sv")), null)
        assertTrue(ok.errors.isEmpty())
        assertEquals("read_verilog -sv \"/p/a\\\"b/x.sv\"", cmds(ok)[0])
    }

    @Test
    fun globCharactersInSourcePathAreErrors() {
        for (bad in listOf("/p/a*b.sv", "/p/a?b.sv", "/p/a[1].sv")) {
            val inv = invoke(filelist(files = listOf(bad)), null)
            assertEquals(bad, 1, inv.errors.size)
            assertTrue(inv.errors[0], "glob" in inv.errors[0])
        }
    }

    @Test
    fun globCharactersInIncdirAreFine() {
        val inv = invoke(filelist(incdirs = listOf("/i/a*b", "/i/c?d", "/i/k[1]")), null)
        assertTrue(inv.errors.isEmpty())
        assertEquals("read_verilog -sv -I/i/a*b -I/i/c?d -I/i/k[1] \"/p/a.sv\"", cmds(inv)[0])
    }

    @Test
    fun fileInBothFilesAndLibfilesIsReadOnce() {
        val inv = invoke(filelist(files = listOf("/p/a.sv", "/p/b.sv"), libfiles = listOf("/p/a.sv", "/l/c.v")), null)
        assertEquals("read_verilog -sv \"/p/a.sv\" \"/p/b.sv\" \"/l/c.v\"", cmds(inv)[0])
    }

    @Test
    fun backslashInLibfileIsError() {
        val inv = invoke(filelist(libfiles = listOf("/l/b\\s.v")), null)
        assertEquals(inv.errors.toString(), 1, inv.errors.size)
        assertTrue(inv.args.toString(), inv.args.none { it.contains("b\\s") })
    }

    @Test
    fun nonAsciiWhitespaceInIncdirIsFine() {
        val inv = invoke(filelist(incdirs = listOf("/i/a\u00A0b", "/i/c\u3000d")), null)
        assertTrue(inv.errors.toString(), inv.errors.isEmpty())
        assertEquals("read_verilog -sv -I/i/a\u00A0b -I/i/c\u3000d \"/p/a.sv\"", cmds(inv)[0])
    }

    @Test
    fun backslashInSourcePathIsErrorButInIncdirIsFine() {
        val bad = invoke(filelist(files = listOf("/p/b\\s/a.sv")), null)
        assertEquals(bad.errors.toString(), 1, bad.errors.size)
        assertTrue(cmds(bad)[0], "b\\s" !in cmds(bad)[0])
        val ok = invoke(filelist(incdirs = listOf("/i/a\\b", "/i/c\\")), null)
        assertTrue(ok.errors.toString(), ok.errors.isEmpty())
        assertEquals("read_verilog -sv -I/i/a\\b -I/i/c\\ \"/p/a.sv\"", cmds(ok)[0])
    }

    @Test
    fun incdirWithNulIsOneErrorAndNoException() {
        assertEquals(1, invoke(filelist(incdirs = listOf("/w/a\u0000b")), null).errors.size)
    }

    @Test
    fun dotDotInIncdirNeverUsesLiteralRelativization() {
        val boom: (Path) -> Path = { throw java.io.IOException("boom") }
        for (dir in listOf("/w w/a/../b", "/w w2/../w w/inc", "/w w/./b")) {
            val inv = invoke(filelist(incdirs = listOf(dir)), null, workingDirectory = "/w w", canonicalize = boom)
            assertEquals(dir + " " + inv.args, 1, inv.errors.size)
        }
    }

    @Test
    fun dotDotInWorkingDirectoryNeverUsesLiteralRelativization() {
        val boom: (Path) -> Path = { throw java.io.IOException("boom") }
        val inv = invoke(filelist(incdirs = listOf("/w w/x/../x/inc")), null, workingDirectory = "/w w/x/../x", canonicalize = boom)
        assertEquals(inv.args.toString(), 1, inv.errors.size)
    }

    @Test
    fun defineValueWithNonWhitespaceControlCharIsError() {
        val inv = invoke(filelist(defines = mapOf("V" to "a\u0001b")), null)
        assertEquals(1, inv.errors.size)
        assertTrue(inv.errors[0], "control" in inv.errors[0])
    }

    @Test
    fun topIdentifierRules() {
        for (bad in listOf("1abc", "-x", "a-b", "\$x")) {
            assertEquals(bad, 1, invoke(filelist(), bad).errors.size)
        }
        for (ok in listOf("a\$b", "_x1", "A")) {
            val inv = invoke(filelist(), ok)
            assertTrue(ok, inv.errors.isEmpty())
            assertEquals("hierarchy -check -top $ok", cmds(inv)[1])
        }
    }

    // ---- yosysReadCommand ----

    private fun read(filelist: Filelist, workingDirectory: String = "/w", canonicalize: (Path) -> Path = { it }) =
        yosysReadCommand(filelist, Path.of(workingDirectory), canonicalize)

    @Test
    fun testReadCommandExactString() {
        val r = read(
            filelist(
                files = listOf("/p/a.sv", "/p/b.sv"),
                libfiles = listOf("/p/a.sv", "/l/c.v"),
                incdirs = listOf("/i/one", "/i/two"),
                defines = linkedMapOf("A" to null, "B" to "2"),
            ),
        )
        assertEquals(
            "read_verilog -sv -DA -DB=2 -I/i/one -I/i/two \"/p/a.sv\" \"/p/b.sv\" \"/l/c.v\"",
            r.command,
        )
        assertTrue(r.notes.isEmpty())
        assertTrue(r.errors.isEmpty())
    }

    @Test
    fun testReadCommandCarriesNotesAndErrors() {
        val r = read(
            filelist(
                files = listOf("/p/b\\"),
                defines = linkedMapOf("" to null),
                libdirs = listOf("/lib1"),
                libexts = listOf(".v"),
                unknownArgs = listOf("-foo"),
            ),
        )
        assertEquals(4, r.notes.size)
        assertTrue(r.notes[0], "empty name" in r.notes[0])
        assertTrue(r.notes[1], "/lib1" in r.notes[1])
        assertTrue(r.notes[2], ".v" in r.notes[2])
        assertTrue(r.notes[3], "-foo" in r.notes[3])
        assertEquals(1, r.errors.size)
        assertTrue(r.errors[0], "/p/b\\" in r.errors[0])
        val none = read(filelist(files = emptyList()))
        assertEquals(listOf("No source files to read."), none.errors)
    }

    @Test
    fun testReadCommandHasNoHierarchyOrSynth() {
        val c = read(filelist()).command
        assertTrue(c, c.startsWith("read_verilog -sv "))
        for (word in listOf("hierarchy", "synth", "stat")) assertTrue(c, word !in c)
    }

    @Test
    fun testInvocationEmbedsReadCommand() {
        val lists = listOf(
            filelist(),
            filelist(defines = linkedMapOf("" to null, "A" to "1"), libdirs = listOf("/l"), unknownArgs = listOf("-x")),
            filelist(incdirs = listOf("/my w/rtl/inc", "/other dir"), files = listOf("/p/a.sv", "/p/q\\")),
            filelist(files = emptyList()),
            filelist(files = listOf("/p/a.sv"), libfiles = listOf("/p/a.sv", "/l/z.v")),
        )
        for (fl in lists) {
            val inv = invoke(fl, "top", workingDirectory = "/my w")
            val r = read(fl, workingDirectory = "/my w")
            assertEquals(r.command, inv.args[3])
            assertEquals("-p", inv.args[2])
            assertEquals(r.notes, inv.notes)
            assertEquals(r.errors, inv.errors)
        }
    }

    @Test
    fun testReadErrorsComeBeforeTopError() {
        val inv = invoke(filelist(files = listOf("/p/x\\")), "a b")
        assertEquals(2, inv.errors.size)
        assertTrue(inv.errors[0], "/p/x\\" in inv.errors[0])
        assertTrue(inv.errors[1], "Top module" in inv.errors[1])
    }
}
