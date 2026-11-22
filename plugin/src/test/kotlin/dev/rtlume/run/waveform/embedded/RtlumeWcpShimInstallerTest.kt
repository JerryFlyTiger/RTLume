package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

class RtlumeWcpShimInstallerTest : TestCase() {

    private lateinit var tmp: Path
    private val rwx = PosixFilePermissions.fromString("rwxr-xr-x")
    private val oldTime = FileTime.fromMillis(1_000_000_000_000L)

    override fun setUp() {
        super.setUp()
        tmp = Files.createTempDirectory("rtlume-shim-inst")
    }

    override fun tearDown() {
        try {
            if (::tmp.isInitialized) EmbeddedTestSupport.deleteAndAssertGone(tmp)
        } finally {
            super.tearDown()
        }
    }

    private fun resource(): ByteArray =
        RtlumeWcpShimInstaller::class.java.getResourceAsStream(RtlumeWcpShimInstaller.RESOURCE)!!.use { it.readAllBytes() }

    private fun names(dir: Path): List<String> =
        Files.list(dir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }

    // 14
    fun testFirstInstallWritesResourceWithExactPermissions() {
        val base = tmp.resolve("shim base")
        val r = RtlumeWcpShimInstaller.install(base, isWindows = false)
        assertEquals(base, r)
        val shim = base.resolve("surfer")
        assertTrue(resource().contentEquals(Files.readAllBytes(shim)))
        assertEquals(rwx, Files.getPosixFilePermissions(shim))
        assertEquals(listOf("surfer"), names(base))
    }

    // 15
    fun testSecondInstallDoesNotRewrite() {
        val base = tmp.resolve("b")
        RtlumeWcpShimInstaller.install(base, isWindows = false)
        val shim = base.resolve("surfer")
        Files.setLastModifiedTime(shim, oldTime)
        assertEquals(base, RtlumeWcpShimInstaller.install(base, isWindows = false))
        assertEquals(oldTime, Files.getLastModifiedTime(shim))
    }

    // 16
    fun testModifiedContentIsRestored() {
        val base = tmp.resolve("b")
        RtlumeWcpShimInstaller.install(base, isWindows = false)
        val shim = base.resolve("surfer")
        // Same length, one byte different: a length-only comparison would not notice.
        val tampered = resource()
        tampered[tampered.size / 2] = (tampered[tampered.size / 2].toInt() xor 1).toByte()
        Files.write(shim, tampered)
        Files.setPosixFilePermissions(shim, PosixFilePermissions.fromString("rw-------"))
        assertEquals(base, RtlumeWcpShimInstaller.install(base, isWindows = false))
        assertTrue(resource().contentEquals(Files.readAllBytes(shim)))
        assertEquals(rwx, Files.getPosixFilePermissions(shim))
        assertEquals(listOf("surfer"), names(base))
    }

    // T10: base/surfer is a non-empty directory: null, no exception, no temp file left
    fun testShimPathIsNonEmptyDirectoryReturnsNullAndLeavesNoTempFile() {
        val base = tmp.resolve("b")
        val shim = base.resolve("surfer")
        Files.createDirectories(shim)
        Files.writeString(shim.resolve("inner"), "x")
        assertNull(RtlumeWcpShimInstaller.install(base, isWindows = false))
        assertEquals(listOf("surfer"), names(base))
        assertTrue(Files.isDirectory(shim))
    }

    // T10: wrong content and mode 000 (unreadable): replaced, not left behind
    fun testUnreadableWrongShimIsReplaced() {
        val base = tmp.resolve("b")
        Files.createDirectories(base)
        val shim = base.resolve("surfer")
        Files.writeString(shim, "#!/bin/sh\necho old\n")
        Files.setPosixFilePermissions(shim, PosixFilePermissions.fromString("---------"))
        assertEquals(base, RtlumeWcpShimInstaller.install(base, isWindows = false))
        assertEquals(rwx, Files.getPosixFilePermissions(shim))
        assertTrue(resource().contentEquals(Files.readAllBytes(shim)))
        assertEquals(listOf("surfer"), names(base))
    }

    // 17
    fun testWrongPermissionsAreFixedWithoutRewriting() {
        val base = tmp.resolve("b")
        RtlumeWcpShimInstaller.install(base, isWindows = false)
        val shim = base.resolve("surfer")
        Files.setPosixFilePermissions(shim, PosixFilePermissions.fromString("rw-r--r--"))
        Files.setLastModifiedTime(shim, oldTime)
        assertEquals(base, RtlumeWcpShimInstaller.install(base, isWindows = false))
        assertEquals(rwx, Files.getPosixFilePermissions(shim))
        assertEquals(oldTime, Files.getLastModifiedTime(shim))
    }

    // 18
    fun testWindowsReturnsNullAndCreatesNothing() {
        val base = tmp.resolve("b")
        assertNull(RtlumeWcpShimInstaller.install(base, isWindows = true))
        assertFalse(Files.exists(base))
    }

    // 19
    fun testPathContainingSeparatorReturnsNull() {
        val base = tmp.resolve("a${File.pathSeparator}b")
        assertNull(RtlumeWcpShimInstaller.install(base, isWindows = false))
        assertFalse(Files.exists(base))
    }

    // 20
    fun testParentIsRegularFileReturnsNull() {
        val file = tmp.resolve("plain")
        Files.writeString(file, "x")
        assertNull(RtlumeWcpShimInstaller.install(file.resolve("sub"), isWindows = false))
        assertTrue(Files.isRegularFile(file))
    }

    // 21
    fun testInstalledShimRunsDirectly() {
        val base = tmp.resolve("shim base")
        assertEquals(base, RtlumeWcpShimInstaller.install(base, isWindows = false))
        val fakeDir = tmp.resolve("fake")
        Files.createDirectories(fakeDir)
        val fake = fakeDir.resolve("surfer")
        Files.writeString(fake, "#!/bin/sh\nfor a in \"\$@\"; do printf 'ARG:%s\\n' \"\$a\"; done > \"\$FAKE_MARKER\"\nexit 0\n")
        Files.setPosixFilePermissions(fake, rwx)
        val marker = tmp.resolve("marker")
        val env = mapOf("PATH" to "$base:$fakeDir:/usr/bin:/bin", "RTLUME_WCP_SHIM_DIR" to base.toString(), "FAKE_MARKER" to marker.toString())
        // First exec of a new executable can stall on macOS: warm both up (bounded), then run the real check.
        run(listOf(fake.toString()), env, 90)
        Files.deleteIfExists(marker)
        run(listOf(base.resolve("surfer").toString(), "warm"), env, 90)
        Files.deleteIfExists(marker)
        assertEquals(0, run(listOf(base.resolve("surfer").toString(), "x"), env, 30))
        assertEquals(listOf("ARG:x"), Files.readAllLines(marker))
    }

    private fun run(cmd: List<String>, env: Map<String, String>, timeoutSec: Long): Int {
        val pb = ProcessBuilder(cmd)
        pb.environment().clear()
        pb.environment().putAll(env)
        pb.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        pb.redirectError(ProcessBuilder.Redirect.DISCARD)
        val p = pb.start()
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            p.waitFor(5, TimeUnit.SECONDS)
            fail("process did not finish in ${timeoutSec}s: $cmd")
        }
        return p.exitValue()
    }
}
