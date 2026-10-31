package dev.rtlume.run.verilator

import com.intellij.execution.ExecutionException
import dev.rtlume.run.filelist.Filelist
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** Plain-JUnit tests for the build helpers (PLAN.md M16 D3/D4). */
class RtlumeVerilatorBuildTest {

    private val tempDirs = mutableListOf<Path>()

    @After
    fun deleteTempDirs() {
        var failure: Throwable? = null
        for (dir in tempDirs) {
            if (!dir.toFile().deleteRecursively() || Files.exists(dir)) {
                failure = AssertionError("couldn't delete $dir")
            }
        }
        failure?.let { throw it }
    }

    private fun newTempDir(prefix: String): Path = Files.createTempDirectory(prefix).also { tempDirs.add(it) }

    private val buildDir = Path.of("/sys/rtlume/verilator/h/abc")
    private val shim = buildDir.resolve(LINEBUF_SHIM_NAME)

    private fun filelist(
        files: List<String> = emptyList(),
        incdirs: List<String> = emptyList(),
        defines: Map<String, String?> = emptyMap(),
    ) = Filelist(files, incdirs, defines, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

    private fun build(
        fl: Filelist,
        top: String = "",
        warningsFatal: Boolean = false,
        trace: Boolean = true,
        extra: List<String> = emptyList(),
    ) = verilatorBuildArgs(buildDir, fl, top, warningsFatal, trace, extra, shim)

    private val fixedHead = listOf("--binary", "-j", "0", "--Mdir", "/sys/rtlume/verilator/h/abc", "-o", "sim")

    @Test
    fun filelistModeDefaults() {
        val fl = filelist(files = listOf("/p/a.sv", "/p/sub/b.sv"), incdirs = listOf("/inc"), defines = mapOf("X" to null, "Y" to "2"))
        assertEquals(
            fixedHead + listOf("-Wno-fatal", "--trace", "-I/inc") +
                listOf("-DX", "-DY=2", "/p/a.sv", "/p/sub/b.sv", "-I/p", "-I/p/sub", shim.toString()),
            build(fl),
        )
    }

    @Test
    fun topModuleWarningsFatalAndTrace() {
        val args = build(filelist(files = listOf("/p/a.sv")), top = "tb", warningsFatal = true, trace = false)
        assertEquals(fixedHead + listOf("--top-module", "tb", "/p/a.sv", "-I/p", shim.toString()), args)
    }

    @Test
    fun noTopModuleFlagWhenBlank() {
        assertTrue("--top-module" !in build(filelist(files = listOf("/p/a.sv")), top = " "))
    }

    @Test
    fun parentDirIncludesAreDistinctAndAfterFilelistIncdirs() {
        val args = build(filelist(files = listOf("/p/a.sv", "/p/b.sv", "/q/c.sv"), incdirs = listOf("/inc1", "/inc2")))
        val incs = args.filter { it.startsWith("-I") }
        assertEquals(listOf("-I/inc1", "-I/inc2", "-I/p", "-I/q"), incs)
    }

    @Test
    fun extraArgsBeforeShimAndShimIsLast() {
        val args = build(filelist(files = listOf("/p/a.sv")), extra = listOf("-Wall", "--x-assign", "0"))
        assertEquals(shim.toString(), args.last())
        assertEquals(listOf("-Wall", "--x-assign", "0", shim.toString()), args.takeLast(4))
    }

    @Test
    fun noPersonalDefinesAreAdded() {
        // Only filelist defines appear; the run config has no personal-define input at all.
        val args = build(filelist(files = listOf("/p/a.sv"), defines = mapOf("A" to "1")))
        assertEquals(listOf("-DA=1"), args.filter { it.startsWith("-D") })
    }

    @Test
    fun buildDirIsStablePerNameAndDistinctAcrossNames() {
        val sys = Path.of("/sys")
        val a1 = verilatorBuildDir(sys, "hash", "My Run")
        assertEquals(a1, verilatorBuildDir(sys, "hash", "My Run"))
        assertNotEquals(a1, verilatorBuildDir(sys, "hash", "Other Run"))
        assertNotEquals(a1, verilatorBuildDir(sys, "hash2", "My Run"))
        assertEquals(Path.of("/sys/rtlume/verilator/hash"), a1.parent)
        assertEquals(16, a1.fileName.toString().length)
        assertTrue(a1.fileName.toString().matches(Regex("[0-9a-f]{16}")))
    }

    @Test
    fun nameHashIsSha256Prefix() {
        // sha256("") = e3b0c44298fc1c14...
        assertEquals("e3b0c44298fc1c14", configurationNameHash(""))
    }

    @Test
    fun shimIsWrittenWithVerbatimContent() {
        val dir = newTempDir("rtlume-shim").resolve("nested")
        val written = writeLinebufShim(dir)
        assertEquals(dir.resolve("rtlume_linebuf.cpp"), written)
        assertEquals(
            "#include <cstdio>\n" +
                "namespace { const int rtlumeLineBuffered = std::setvbuf(stdout, nullptr, _IOLBF, BUFSIZ); }\n",
            Files.readString(written),
        )
    }

    @Test
    fun secondShimWriteKeepsMtime() {
        val dir = newTempDir("rtlume-shim")
        val shimPath = writeLinebufShim(dir)
        val old = FileTime.fromMillis(1_000_000_000_000L)
        Files.setLastModifiedTime(shimPath, old)
        writeLinebufShim(dir)
        assertEquals(old, Files.getLastModifiedTime(shimPath))
    }

    @Test
    fun differingShimContentIsRewritten() {
        val dir = newTempDir("rtlume-shim")
        val shimPath = writeLinebufShim(dir)
        Files.writeString(shimPath, "stale")
        Files.setLastModifiedTime(shimPath, FileTime.fromMillis(1_000_000_000_000L))
        writeLinebufShim(dir)
        assertEquals(LINEBUF_SHIM_SOURCE, Files.readString(shimPath))
        assertNotEquals(FileTime.fromMillis(1_000_000_000_000L), Files.getLastModifiedTime(shimPath))
    }

    @Test
    fun nonUtf8ShimIsOverwritten() {
        val dir = newTempDir("rtlume-shim")
        Files.write(dir.resolve(LINEBUF_SHIM_NAME), byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0xc3.toByte()))
        val shimPath = writeLinebufShim(dir)
        assertEquals(LINEBUF_SHIM_SOURCE, Files.readString(shimPath))
    }

    // ---- prepareBuildDir (fingerprint) ----

    private fun dirWithSentinel(fingerprint: String?): Pair<Path, Path> {
        val dir = newTempDir("rtlume-fp").resolve("b")
        Files.createDirectories(dir)
        val sentinel = dir.resolve("sentinel.o")
        Files.writeString(sentinel, "x")
        if (fingerprint != null) Files.writeString(dir.resolve(TOOLCHAIN_FINGERPRINT_NAME), fingerprint)
        return dir to sentinel
    }

    @Test
    fun missingFingerprintClearsDirectoryAndWritesFingerprint() {
        val (dir, sentinel) = dirWithSentinel(null)
        prepareBuildDir(dir, "/opt/v/bin/verilator")
        assertFalse(Files.exists(sentinel))
        assertEquals("/opt/v/bin/verilator", Files.readString(dir.resolve(TOOLCHAIN_FINGERPRINT_NAME)))
    }

    @Test
    fun matchingFingerprintKeepsDirectory() {
        val (dir, sentinel) = dirWithSentinel("/opt/v/bin/verilator")
        prepareBuildDir(dir, "/opt/v/bin/verilator")
        assertTrue(Files.exists(sentinel))
        assertEquals("/opt/v/bin/verilator", Files.readString(dir.resolve(TOOLCHAIN_FINGERPRINT_NAME)))
    }

    @Test
    fun differentFingerprintClearsDirectoryAndRewritesFingerprint() {
        val (dir, sentinel) = dirWithSentinel("/old/verilator")
        val nested = dir.resolve("sub").resolve("deeper")
        Files.createDirectories(nested)
        Files.writeString(nested.resolve("x.d"), "x")
        prepareBuildDir(dir, "/new/verilator")
        assertFalse(Files.exists(sentinel))
        assertFalse(Files.exists(dir.resolve("sub"), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals("/new/verilator", Files.readString(dir.resolve(TOOLCHAIN_FINGERPRINT_NAME)))
    }

    @Test
    fun deleteRecursivelyNoFollowRemovesNestedDirectories() {
        val dir = newTempDir("rtlume-del").resolve("b")
        val deep = dir.resolve("a").resolve("b").resolve("c")
        Files.createDirectories(deep)
        Files.writeString(dir.resolve("top.o"), "x")
        Files.writeString(dir.resolve("a").resolve("mid.o"), "x")
        Files.writeString(deep.resolve("leaf.o"), "x")
        deleteRecursivelyNoFollow(dir)
        assertFalse(Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun nonExistentDirectoryIsCreatedWithFingerprint() {
        val dir = newTempDir("rtlume-fp").resolve("a").resolve("b")
        prepareBuildDir(dir, "/v")
        assertEquals("/v", Files.readString(dir.resolve(TOOLCHAIN_FINGERPRINT_NAME)))
    }

    @Test
    fun nonUtf8FingerprintClearsDirectory() {
        val (dir, sentinel) = dirWithSentinel(null)
        Files.write(dir.resolve(TOOLCHAIN_FINGERPRINT_NAME), byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0xc3.toByte()))
        prepareBuildDir(dir, "/v")
        assertFalse(Files.exists(sentinel))
        assertEquals("/v", Files.readString(dir.resolve(TOOLCHAIN_FINGERPRINT_NAME)))
    }

    @Test
    fun clearingDirectoryDoesNotFollowSymlinks() {
        val (dir, _) = dirWithSentinel("/old")
        val outside = newTempDir("rtlume-outside")
        val precious = outside.resolve("precious.txt")
        Files.writeString(precious, "keep")
        Files.createSymbolicLink(dir.resolve("link"), outside)
        prepareBuildDir(dir, "/new")
        assertTrue(Files.exists(precious))
        assertFalse(Files.exists(dir.resolve("link"), java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    // ---- realPathOrSelf ----

    @Test
    fun realPathOrSelfResolvesSymlink() {
        val dir = newTempDir("rtlume-real").toRealPath()
        val target = dir.resolve("target.txt")
        Files.writeString(target, "x")
        val link = Files.createSymbolicLink(dir.resolve("link.txt"), target)
        assertEquals(target.toString(), realPathOrSelf(link.toString()))
    }

    @Test
    fun realPathOrSelfReturnsInputWhenMissing() {
        assertEquals("/no/such/verilator-xyz", realPathOrSelf("/no/such/verilator-xyz"))
    }

    // ---- sanitize / chooseBuildDir ----

    @Test
    fun sanitizeReplacesCharsOutsideAllowedSet() {
        assertEquals("a_b_c-d.e_f", sanitizeDirSegment("a b/c-d.e\u00e9f"))
        assertEquals("abcXYZ09._-", sanitizeDirSegment("abcXYZ09._-"))
        assertEquals("______", sanitizeDirSegment("\$&;'\"`"))
    }

    @Test
    fun buildDirSanitizesLocationHash() {
        val dir = verilatorBuildDir(Path.of("/sys"), "My Proj.abc(1)", "n")
        assertEquals("My_Proj.abc_1_", dir.parent.fileName.toString())
    }

    @Test
    fun chooseBuildDirPicksFirstSafeCandidate() {
        assertEquals(
            verilatorBuildDir(Path.of("/a/b"), "h", "n"),
            chooseBuildDir(listOf(Path.of("/a/b"), Path.of("/c/d")), "h", "n"),
        )
    }

    @Test
    fun chooseBuildDirSkipsWhitespaceCandidates() {
        assertEquals(
            verilatorBuildDir(Path.of("/tmp/x"), "h", "n"),
            chooseBuildDir(listOf(Path.of("/Users/J D/Library"), Path.of("/tmp/x")), "h", "n"),
        )
    }

    @Test
    fun chooseBuildDirSkipsEveryUnsafeCharacter() {
        val expected = "'\"`\$&;|()<>#*?[]{}!~\\:"
        assertEquals(expected, UNSAFE_BUILD_PATH_CHARS)
        for (c in expected) {
            val bad = Path.of("/base${c}x")
            val good = Path.of("/ok")
            assertEquals("char '$c'", verilatorBuildDir(good, "h", "n"), chooseBuildDir(listOf(bad, good), "h", "n"))
        }
    }

    @Test
    fun chooseBuildDirThrowsListingOffendingChars() {
        try {
            chooseBuildDir(listOf(Path.of("/a b"), Path.of("/c\$d")), "h", "n")
            fail("expected ExecutionException")
        } catch (e: ExecutionException) {
            val msg = e.message.orEmpty()
            val spaceDir = verilatorBuildDir(Path.of("/a b"), "h", "n")
            val dollarDir = verilatorBuildDir(Path.of("/c\$d"), "h", "n")
            assertTrue(msg, msg.contains("$spaceDir (whitespace)"))
            assertTrue(msg, msg.contains("$dollarDir ('$')"))
        }
    }

    @Test
    fun chooseBuildDirSkipsTabAndNewlineCandidates() {
        val good = Path.of("/ok")
        for (ws in listOf("\t", "\n")) {
            val bad = Path.of("/base${ws}x")
            assertEquals("ws ${ws.codePointAt(0)}", verilatorBuildDir(good, "h", "n"), chooseBuildDir(listOf(bad, good), "h", "n"))
        }
    }

    @Test
    fun unsafeCharsEmptyForPlainPath() {
        assertTrue(unsafeBuildPathChars("/Users/me/Library/x-1_2.3/abc").isEmpty())
    }

    // ---- No rule to make target ----

    @Test
    fun shouldDeleteOnlyOnExit2WithMarker() {
        assertTrue(shouldDeleteBuildDir(2, true))
        assertFalse(shouldDeleteBuildDir(2, false))
        assertFalse(shouldDeleteBuildDir(1, true))
        assertFalse(shouldDeleteBuildDir(0, true))
    }

    @Test
    fun detectorSeesMarkerInOneChunk() {
        val d = MakeNoRuleDetector()
        d.onText("make: *** No rule to make target 'x.h', needed by 'y.o'.  Stop.\n")
        assertTrue(d.seen)
    }

    @Test
    fun detectorSeesMarkerSplitAcrossChunks() {
        val d = MakeNoRuleDetector()
        d.onText("make: *** No rule to ma")
        assertFalse(d.seen)
        d.onText("ke target 'x.h'")
        assertTrue(d.seen)
    }

    @Test
    fun detectorSeesMarkerSplitAtLastCharacter() {
        val d = MakeNoRuleDetector()
        d.onText("make: *** No rule to make targe")
        assertFalse(d.seen)
        d.onText("t")
        assertTrue(d.seen)
    }

    @Test
    fun detectorSeesMarkerFedCharByChar() {
        val d = MakeNoRuleDetector()
        for (c in "make: *** No rule to make target 'x.h'") d.onText(c.toString())
        assertTrue(d.seen)
    }

    @Test
    fun detectorIgnoresUnrelatedOutput() {
        val d = MakeNoRuleDetector()
        d.onText("%Error: something\n")
        d.onText("No rule to\n")
        d.onText(" make target")
        assertFalse(d.seen)
    }
}
