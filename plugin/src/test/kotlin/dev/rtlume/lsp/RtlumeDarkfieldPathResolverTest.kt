package dev.rtlume.lsp

import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.nio.file.Files

/**
 * PLAN.md M12-1: Darkfield is opt-in. Blank darkfield-lsp path means disabled
 * (never PATH, never bundled), and each bad value names the field it came from.
 */
class RtlumeDarkfieldPathResolverTest : RtlumePlatformTestCase() {

    private lateinit var realTempDir: File

    override fun setUp() {
        super.setUp()
        realTempDir = Files.createTempDirectory("rtlume-darkfield-path-test").toFile()
    }

    override fun tearDown() {
        try {
            RtlumeSettings.getInstance().darkfieldLspPath = ""
            RtlumeSettings.getInstance().darkfieldUvmSrcPath = ""
            realTempDir.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun fakeExecutable(name: String = "darkfield-lsp"): File =
        File(realTempDir, name).apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }

    fun testBlankLspPathIsDisabled() {
        RtlumeSettings.getInstance().darkfieldLspPath = "   "
        assertEquals(RtlumeDarkfieldPathResolver.Resolution.Disabled, RtlumeDarkfieldPathResolver.resolve())
    }

    fun testOnlyUvmPathSetIsStillDisabled() {
        RtlumeSettings.getInstance().darkfieldUvmSrcPath = realTempDir.absolutePath
        assertEquals(RtlumeDarkfieldPathResolver.Resolution.Disabled, RtlumeDarkfieldPathResolver.resolve())
    }

    fun testMissingLspPathIsNotFound() {
        val missing = File(realTempDir, "nope").absolutePath
        // Surrounding whitespace must be trimmed in the value reported back.
        RtlumeSettings.getInstance().darkfieldLspPath = "  $missing\t"
        assertEquals(
            RtlumeDarkfieldPathResolver.Resolution.NotFound(RtlumeDarkfieldPathResolver.Field.DARKFIELD_LSP, missing),
            RtlumeDarkfieldPathResolver.resolve(),
        )
    }

    fun testNonExecutableLspPathIsNotFound() {
        val file = File(realTempDir, "not-executable").apply {
            writeText("x")
            setExecutable(false)
        }
        RtlumeSettings.getInstance().darkfieldLspPath = file.absolutePath
        assertEquals(
            RtlumeDarkfieldPathResolver.Resolution.NotFound(RtlumeDarkfieldPathResolver.Field.DARKFIELD_LSP, file.absolutePath),
            RtlumeDarkfieldPathResolver.resolve(),
        )
    }

    fun testExecutableWithBlankUvmIsFoundWithoutUvm() {
        val exe = fakeExecutable()
        RtlumeSettings.getInstance().darkfieldLspPath = exe.absolutePath
        assertEquals(
            RtlumeDarkfieldPathResolver.Resolution.Found(exe.canonicalPath, null),
            RtlumeDarkfieldPathResolver.resolve(),
        )
    }

    fun testExecutableWithExistingUvmDirIsFoundWithUvm() {
        val exe = fakeExecutable()
        val uvm = File(realTempDir, "uvm-src").apply { mkdirs() }
        RtlumeSettings.getInstance().darkfieldLspPath = exe.absolutePath
        RtlumeSettings.getInstance().darkfieldUvmSrcPath = uvm.absolutePath
        assertEquals(
            RtlumeDarkfieldPathResolver.Resolution.Found(exe.canonicalPath, uvm.canonicalPath),
            RtlumeDarkfieldPathResolver.resolve(),
        )
    }

    fun testMissingUvmDirIsNotFoundForUvmField() {
        val exe = fakeExecutable()
        val missing = File(realTempDir, "no-uvm").absolutePath
        RtlumeSettings.getInstance().darkfieldLspPath = exe.absolutePath
        RtlumeSettings.getInstance().darkfieldUvmSrcPath = " $missing "
        assertEquals(
            RtlumeDarkfieldPathResolver.Resolution.NotFound(RtlumeDarkfieldPathResolver.Field.UVM_SRC, missing),
            RtlumeDarkfieldPathResolver.resolve(),
        )
    }

    fun testUvmPathThatIsAFileIsNotFoundForUvmField() {
        val exe = fakeExecutable()
        val file = File(realTempDir, "uvm-is-file").apply { writeText("x") }
        RtlumeSettings.getInstance().darkfieldLspPath = exe.absolutePath
        RtlumeSettings.getInstance().darkfieldUvmSrcPath = file.absolutePath
        assertEquals(
            RtlumeDarkfieldPathResolver.Resolution.NotFound(RtlumeDarkfieldPathResolver.Field.UVM_SRC, file.absolutePath),
            RtlumeDarkfieldPathResolver.resolve(),
        )
    }

    fun testLspPathThatIsADirectoryIsNotFound() {
        RtlumeSettings.getInstance().darkfieldLspPath = realTempDir.absolutePath
        assertEquals(
            RtlumeDarkfieldPathResolver.Resolution.NotFound(RtlumeDarkfieldPathResolver.Field.DARKFIELD_LSP, realTempDir.absolutePath),
            RtlumeDarkfieldPathResolver.resolve(),
        )
    }

    fun testLspPathWithSurroundingWhitespaceIsFoundTrimmed() {
        val exe = fakeExecutable()
        RtlumeSettings.getInstance().darkfieldLspPath = " ${exe.absolutePath} "
        assertEquals(
            RtlumeDarkfieldPathResolver.Resolution.Found(exe.canonicalPath, null),
            RtlumeDarkfieldPathResolver.resolve(),
        )
    }

    fun testBlankUvmPathMeansNoUvmDir() {
        val exe = fakeExecutable()
        RtlumeSettings.getInstance().darkfieldLspPath = exe.absolutePath
        RtlumeSettings.getInstance().darkfieldUvmSrcPath = "   "
        assertEquals(
            RtlumeDarkfieldPathResolver.Resolution.Found(exe.canonicalPath, uvmSrcDir = null),
            RtlumeDarkfieldPathResolver.resolve(),
        )
    }

    /** Darkfield finds its sibling analyzer next to argv[0]'s real location, so symlinks must be resolved. */
    fun testSymlinkedLspAndUvmPathsAreReturnedCanonical() {
        val real = fakeExecutable("real-darkfield-lsp")
        val link = File(realTempDir, "link-darkfield-lsp")
        Files.createSymbolicLink(link.toPath(), real.toPath())
        val realUvm = File(realTempDir, "real-uvm").apply { mkdirs() }
        val linkUvm = File(realTempDir, "link-uvm")
        Files.createSymbolicLink(linkUvm.toPath(), realUvm.toPath())
        RtlumeSettings.getInstance().darkfieldLspPath = link.absolutePath
        RtlumeSettings.getInstance().darkfieldUvmSrcPath = linkUvm.absolutePath
        assertEquals(
            RtlumeDarkfieldPathResolver.Resolution.Found(real.canonicalPath, realUvm.canonicalPath),
            RtlumeDarkfieldPathResolver.resolve(),
        )
        RtlumeSettings.getInstance().darkfieldUvmSrcPath = ""
        assertEquals(
            RtlumeDarkfieldPathResolver.Resolution.Found(real.canonicalPath, null),
            RtlumeDarkfieldPathResolver.resolve(),
        )
    }

    fun testRelativePathsAreReturnedAbsolute() {
        // Relative to the JVM's working directory: build the relative path from it.
        val cwd = File("").absoluteFile
        val exe = File.createTempFile("darkfield-rel", "", cwd).apply {
            deleteOnExit()
            writeText("#!/bin/sh\n")
            setExecutable(true)
        }
        val uvm = Files.createTempDirectory(cwd.toPath(), "uvm-rel").toFile().apply { deleteOnExit() }
        RtlumeSettings.getInstance().darkfieldLspPath = exe.name
        RtlumeSettings.getInstance().darkfieldUvmSrcPath = uvm.name
        try {
            val found = RtlumeDarkfieldPathResolver.resolve() as RtlumeDarkfieldPathResolver.Resolution.Found
            assertTrue(File(found.lspPath).isAbsolute)
            assertEquals(exe.canonicalPath, found.lspPath)
            assertTrue(File(found.uvmSrcDir!!).isAbsolute)
            assertEquals(uvm.canonicalPath, found.uvmSrcDir)

            // The blank-UVM branch builds its result separately.
            RtlumeSettings.getInstance().darkfieldUvmSrcPath = ""
            val noUvm = RtlumeDarkfieldPathResolver.resolve() as RtlumeDarkfieldPathResolver.Resolution.Found
            assertEquals(exe.canonicalPath, noUvm.lspPath)
        } finally {
            exe.delete()
            uvm.delete()
        }
    }
}
