package dev.rtlume.run.waveform

import junit.framework.TestCase
import java.io.File
import java.nio.file.Path

/**
 * PLAN.md §4 M5c spec 2/5: "第一個 token 解析（絕對路徑、PATH、slang-server cwd）".
 */
class RtlumeWaveformViewerTest : TestCase() {

    fun testFirstTokenSimple() {
        assertEquals("surfer", RtlumeWaveformViewer.firstToken("surfer --wcp-initiate {}"))
    }

    fun testFirstTokenBlankIsNull() {
        assertNull(RtlumeWaveformViewer.firstToken("   "))
        assertNull(RtlumeWaveformViewer.firstToken(""))
    }

    /**
     * PLAN.md §4 M5c 第 1 輪冷讀 item 1: slang-server tokenizes with
     * `std::stringstream >> token` (`~/Developer/slang-server`
     * `src/ast/WcpClient.cpp:82-90`) - plain whitespace splitting, no shell
     * quoting. A quote character is just another literal character in the
     * token, the same as `execvp` would see it (server never goes through a
     * shell). Getting this wrong the other way - honoring quotes we shouldn't
     * - made us think a space-containing quoted path resolved when the
     * server would actually `execvp` on just the bit before the first space
     * and hang.
     */
    fun testFirstTokenQuoteIsALiteralCharacterNotADelimiter() {
        assertEquals(
            "\"/Applications/My",
            RtlumeWaveformViewer.firstToken("\"/Applications/My Surfer\" --wcp-initiate {}"),
        )
    }

    fun testFirstTokenAbsolutePathNoQuotes() {
        assertEquals("/usr/local/bin/surfer", RtlumeWaveformViewer.firstToken("/usr/local/bin/surfer --wcp-initiate {}"))
    }

    fun testIsAvailableAbsoluteExistingExecutable() {
        // /bin/ls exists and is executable on every macOS/Linux CI box this runs on.
        assertTrue(RtlumeWaveformViewer.isAvailable("/bin/ls --wcp-initiate {}", projectRoot = null))
    }

    fun testIsAvailableAbsoluteMissingExecutable() {
        val missing = File.createTempFile("rtlume-missing-viewer", "").also { it.delete() }
        assertFalse(RtlumeWaveformViewer.isAvailable("${missing.absolutePath} --wcp-initiate {}", projectRoot = null))
    }

    fun testIsAvailablePathLookupFound() {
        // "ls" is on PATH on every macOS/Linux box this runs on.
        assertTrue(RtlumeWaveformViewer.isAvailable("ls --wcp-initiate {}", projectRoot = null))
    }

    fun testIsAvailablePathLookupNotFound() {
        assertFalse(RtlumeWaveformViewer.isAvailable("rtlume-definitely-not-a-real-executable-xyz --wcp-initiate {}", projectRoot = null))
    }

    fun testIsAvailableBlankCommand() {
        assertFalse(RtlumeWaveformViewer.isAvailable("", projectRoot = null))
    }

    fun testDefaultCommandUsesSurferWhichIsNotInstalledHere() {
        // Documents the M5c 開工前偵察 fact this machine tests against: Surfer isn't installed.
        assertFalse(RtlumeWaveformViewer.isAvailable(RtlumeWcpCommandResolver.DEFAULT_WCP_COMMAND, projectRoot = null))
    }

    /**
     * PLAN.md §4 M5c 第 1 輪冷讀 item 7: a first token containing `/` but not
     * absolute (e.g. `tools/surfer`) is what `execvp` would resolve relative
     * to slang-server's own cwd - the project root, since that's the LSP
     * server's working directory - never via a PATH search.
     */
    fun testIsAvailableRelativeTokenWithSlashResolvesAgainstProjectRootNotPath() {
        val projectDir = File.createTempFile("rtlume-project-root", "").apply { delete(); mkdirs() }
        val toolsDir = File(projectDir, "tools").apply { mkdirs() }
        val viewer = File(toolsDir, "surfer")
        viewer.writeText("#!/bin/sh\nexit 0\n")
        viewer.setExecutable(true)
        try {
            assertTrue(
                RtlumeWaveformViewer.isAvailable("tools/surfer --wcp-initiate {}", projectRoot = projectDir.toPath()),
            )
        } finally {
            viewer.delete()
            toolsDir.delete()
            projectDir.delete()
        }
    }

    fun testIsAvailableRelativeTokenWithSlashIsNotSearchedOnPath() {
        // "bin/ls" isn't a real executable relative to any project root, and
        // must not fall back to searching PATH for a bare "ls" either.
        val projectDir = File.createTempFile("rtlume-project-root", "").apply { delete(); mkdirs() }
        try {
            assertFalse(
                RtlumeWaveformViewer.isAvailable("bin/ls --wcp-initiate {}", projectRoot = projectDir.toPath()),
            )
        } finally {
            projectDir.delete()
        }
    }

    fun testIsAvailableRelativeTokenWithSlashAndNoProjectRootIsUnavailable() {
        assertFalse(RtlumeWaveformViewer.isAvailable("tools/surfer --wcp-initiate {}", projectRoot = null as Path?))
    }

    /**
     * PLAN.md §4 M5c 第 2 輪冷讀 item 1: [RtlumeWaveformViewer.bracesAreConservativelyValid]
     * mirrors slang-server's `fmt::format(fmt::runtime(wcpCommand), port)`
     * (`~/Developer/slang-server` `src/ast/WcpClient.cpp:35`, no try/catch
     * around it in the forked child) - only exactly one bare `{}` is safe;
     * anything else (none, or two or more) throws `fmt::format_error` and
     * hangs the parent's `accept()` forever, or (no `{}` at all) leaves the
     * viewer with no port.
     */
    fun testBracesAreConservativelyValidBareBraces() {
        assertTrue(RtlumeWaveformViewer.bracesAreConservativelyValid("surfer --wcp-initiate {}"))
    }

    fun testBracesAreConservativelyValidTwoBareBracesIsInvalid() {
        assertFalse(RtlumeWaveformViewer.bracesAreConservativelyValid("surfer {} {}"))
    }

    fun testBracesAreConservativelyValidNoBracesIsInvalid() {
        assertFalse(RtlumeWaveformViewer.bracesAreConservativelyValid("surfer --wcp-initiate"))
    }

    fun testBracesAreConservativelyValidDoubleBracesIsInvalid() {
        assertFalse(RtlumeWaveformViewer.bracesAreConservativelyValid("surfer {{}}"))
    }

    fun testBracesAreConservativelyValidIndexedArgumentIsInvalid() {
        assertFalse(RtlumeWaveformViewer.bracesAreConservativelyValid("surfer {0}"))
    }

    fun testBracesAreConservativelyValidFormattedArgumentIsInvalid() {
        assertFalse(RtlumeWaveformViewer.bracesAreConservativelyValid("surfer {:d}"))
    }

    fun testBracesAreConservativelyValidNamedArgumentIsInvalid() {
        assertFalse(RtlumeWaveformViewer.bracesAreConservativelyValid("surfer {a,b}"))
    }

    fun testBracesAreConservativelyValidLoneOpenBraceIsInvalid() {
        assertFalse(RtlumeWaveformViewer.bracesAreConservativelyValid("surfer {"))
    }

    fun testBracesAreConservativelyValidLoneCloseBraceIsInvalid() {
        assertFalse(RtlumeWaveformViewer.bracesAreConservativelyValid("surfer }"))
    }

    fun testIsAvailableFalseWhenBracesAreNotConservativelyValidEvenIfViewerResolves() {
        // /bin/ls exists and is executable, but "{0}" is not a bare "{}".
        assertFalse(RtlumeWaveformViewer.isAvailable("/bin/ls {0}", projectRoot = null))
    }

    /**
     * PLAN.md §4 M5c 第 2 輪冷讀 item 3: an embedded NUL (as a JSON `"\u0000"`
     * escape might produce) makes `Path.resolve` throw `InvalidPathException`
     * on macOS/Linux - must be treated as "can't resolve", not propagate.
     */
    fun testIsAvailableRelativeTokenWithInvalidPathCharacterIsUnavailableNotThrowing() {
        val projectDir = File.createTempFile("rtlume-project-root", "").apply { delete(); mkdirs() }
        try {
            assertFalse(
                RtlumeWaveformViewer.isAvailable("tools/sur\u0000fer --wcp-initiate {}", projectRoot = projectDir.toPath()),
            )
        } finally {
            projectDir.delete()
        }
    }

    /**
     * PLAN.md §4 M5c 第 2 輪冷讀 item 5: [RtlumeWaveformViewer.firstToken] must
     * only skip ASCII whitespace, matching `std::stringstream >> token`'s
     * `std::isspace` in the "C" locale - a leading Unicode space (e.g.
     * U+00A0 NBSP) is not whitespace to the server and must fold into the
     * token instead of being trimmed away.
     */
    fun testFirstTokenDoesNotTrimUnicodeWhitespace() {
        assertEquals(" surfer", RtlumeWaveformViewer.firstToken(" surfer --wcp-initiate {}"))
    }
}
