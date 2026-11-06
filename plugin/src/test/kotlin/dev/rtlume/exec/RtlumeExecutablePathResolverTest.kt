package dev.rtlume.exec

import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.lsp.RtlumeServerPathResolver
import dev.rtlume.format.RtlumeVeribleFormatPathResolver
import dev.rtlume.lint.RtlumeVeribleLintPathResolver
import dev.rtlume.lint.RtlumeVerilatorPathResolver
import dev.rtlume.run.cocotb.RtlumeCocotbConfigPathResolver
import dev.rtlume.run.cocotb.RtlumeMakePathResolver
import dev.rtlume.run.yosys.RtlumeYosysPathResolver
import dev.rtlume.schematic.RtlumeDotPathResolver
import dev.rtlume.project.generator.RtlumeBenderPathResolver
import dev.rtlume.project.generator.RtlumeFusesocPathResolver
import dev.rtlume.run.iverilog.RtlumeIverilogPathResolver
import dev.rtlume.run.iverilog.RtlumeVvpPathResolver
import dev.rtlume.run.waveform.RtlumeWaveformViewer
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.nio.file.Files

/**
 * PLAN.md §4 D10, M7d: bundled resolution order is "configured → bundled →
 * PATH", opt-in per call. Uses a real filesystem temp directory (not
 * [myFixture]'s in-memory one - [RtlumeExecutablePathResolver] calls
 * `java.io.File`, which can't see the light fixture's virtual filesystem),
 * matching [dev.rtlume.lsp.RtlumeServerPathResolverTest].
 */
class RtlumeExecutablePathResolverTest : RtlumePlatformTestCase() {

    private lateinit var realTempDir: File
    private lateinit var bundledDir: File
    private lateinit var savedProvider: () -> File?

    override fun setUp() {
        super.setUp()
        savedProvider = RtlumeExecutablePathResolver.bundledDirProvider
        realTempDir = Files.createTempDirectory("rtlume-executable-path-test").toFile()
        bundledDir = File(realTempDir, "bin").apply { mkdirs() }
    }

    override fun tearDown() {
        try {
            // Restore the global provider first, so nothing below can leave the fake one installed.
            RtlumeExecutablePathResolver.bundledDirProvider = savedProvider
            RtlumeSettings.getInstance().iverilogPath = ""
            RtlumeSettings.getInstance().vvpPath = ""
            RtlumeSettings.getInstance().slangServerPath = ""
            RtlumeSettings.getInstance().veribleFormatPath = ""
            RtlumeSettings.getInstance().veribleLintPath = ""
            RtlumeSettings.getInstance().verilatorPath = ""
            RtlumeSettings.getInstance().yosysPath = ""
            RtlumeSettings.getInstance().dotPath = ""
            RtlumeSettings.getInstance().makePath = ""
            RtlumeSettings.getInstance().cocotbConfigPath = ""
            RtlumeSettings.getInstance().benderPath = ""
            RtlumeSettings.getInstance().fusesocPath = ""
            realTempDir.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun writeExecutable(dir: File, name: String): File =
        File(dir, name).apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }

    fun testConfiguredWinsOverBundled() {
        writeExecutable(bundledDir, "slang-server")
        val configured = writeExecutable(realTempDir, "configured-slang-server")
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }

        val resolution = RtlumeExecutablePathResolver.resolve("slang-server", configured.absolutePath, useBundled = true)
        assertEquals(RtlumeExecutablePathResolver.Resolution.Found(configured.absolutePath), resolution)
    }

    fun testBundledWinsOverPathWhenConfiguredIsBlank() {
        val bundledSh = writeExecutable(bundledDir, "sh")
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }

        val resolution = RtlumeExecutablePathResolver.resolve("sh", "", useBundled = true)
        assertTrue(resolution is RtlumeExecutablePathResolver.Resolution.Found)
        val foundPath = (resolution as RtlumeExecutablePathResolver.Resolution.Found).path
        assertEquals(bundledSh.absolutePath, foundPath)
        assertTrue(File(foundPath).parentFile.canonicalFile == bundledDir.canonicalFile)
    }

    fun testBundledFileNotExecutableFallsThroughToPath() {
        val notExecutable = File(bundledDir, "sh")
        notExecutable.writeText("not a real binary")
        notExecutable.setExecutable(false)
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }

        val resolution = RtlumeExecutablePathResolver.resolve("sh", "", useBundled = true)
        assertTrue(resolution is RtlumeExecutablePathResolver.Resolution.Found)
        val foundPath = (resolution as RtlumeExecutablePathResolver.Resolution.Found).path
        assertTrue(File(foundPath).parentFile.canonicalFile != bundledDir.canonicalFile)
    }

    fun testOptOutCallerIgnoresBundled() {
        writeExecutable(bundledDir, "iverilog")
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }

        // dev/gate.sh requires a real iverilog on this machine's PATH, so
        // resolution must succeed - but an opt-out caller must never pick up
        // the bundled fake, so whatever it finds must not live in bundledDir.
        val resolution = RtlumeIverilogPathResolver.resolve()
        assertTrue(resolution is RtlumeExecutablePathResolver.Resolution.Found)
        val foundPath = (resolution as RtlumeExecutablePathResolver.Resolution.Found).path
        assertTrue(File(foundPath).parentFile.canonicalFile != bundledDir.canonicalFile)
    }

    fun testConfiguredNotExecutableWithBundledPresentIsNotFoundNoFallThrough() {
        writeExecutable(bundledDir, "slang-server")
        val notExecutable = File(realTempDir, "not-executable")
        notExecutable.writeText("not a real binary")
        notExecutable.setExecutable(false)
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }

        val resolution = RtlumeExecutablePathResolver.resolve("slang-server", notExecutable.absolutePath, useBundled = true)
        assertEquals(RtlumeExecutablePathResolver.Resolution.NotFound(notExecutable.absolutePath), resolution)
    }

    fun testBundledDirAbsentLeavesPathBehaviourUnchanged() {
        val missingBundledDir = File(realTempDir, "does-not-exist-bin")
        RtlumeExecutablePathResolver.bundledDirProvider = { missingBundledDir }

        val resolution = RtlumeExecutablePathResolver.resolve("sh", "", useBundled = true)
        assertTrue(resolution is RtlumeExecutablePathResolver.Resolution.Found)
        val foundPath = (resolution as RtlumeExecutablePathResolver.Resolution.Found).path
        assertTrue(File(foundPath).parentFile.canonicalFile != bundledDir.canonicalFile)
    }

    fun testServerPathResolverOptsIntoBundled() {
        val bundledSlangServer = writeExecutable(bundledDir, "slang-server")
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }
        RtlumeSettings.getInstance().slangServerPath = ""

        val resolution = RtlumeServerPathResolver.resolve()
        assertEquals(RtlumeServerPathResolver.Resolution.Found(bundledSlangServer.absolutePath), resolution)
    }

    fun testVeribleFormatPathResolverOptsIntoBundled() {
        val bundledFormat = writeExecutable(bundledDir, RtlumeVeribleFormatPathResolver.COMMAND)
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }
        RtlumeSettings.getInstance().veribleFormatPath = ""

        val resolution = RtlumeVeribleFormatPathResolver.resolve()
        assertEquals(RtlumeExecutablePathResolver.Resolution.Found(bundledFormat.absolutePath), resolution)
    }

    fun testVeribleLintPathResolverOptsIntoBundled() {
        val bundledLint = writeExecutable(bundledDir, RtlumeVeribleLintPathResolver.COMMAND)
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }
        RtlumeSettings.getInstance().veribleLintPath = ""

        val resolution = RtlumeVeribleLintPathResolver.resolve()
        assertEquals(RtlumeExecutablePathResolver.Resolution.Found(bundledLint.absolutePath), resolution)
    }

    fun testVvpResolverOptsOutOfBundled() {
        writeExecutable(bundledDir, "vvp")
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }

        // dev/gate.sh requires a real iverilog install on this machine's
        // PATH, and vvp ships alongside iverilog - so resolution must
        // succeed, but an opt-out caller must never pick up the bundled
        // fake, so whatever it finds must not live in bundledDir.
        val resolution = RtlumeVvpPathResolver.resolve()
        assertTrue(resolution is RtlumeExecutablePathResolver.Resolution.Found)
        val foundPath = (resolution as RtlumeExecutablePathResolver.Resolution.Found).path
        assertTrue(File(foundPath).parentFile.canonicalFile != bundledDir.canonicalFile)
    }

    fun testVerilatorResolverOptsOutOfBundled() {
        // A fake "verilator" in the bundled dir must never be picked up, even
        // when verilator is not installed (then NotFound is the right answer).
        val bundledFake = writeExecutable(bundledDir, RtlumeVerilatorPathResolver.COMMAND)
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }
        RtlumeSettings.getInstance().verilatorPath = ""

        val resolution = RtlumeVerilatorPathResolver.resolve()
        if (resolution is RtlumeExecutablePathResolver.Resolution.Found) {
            assertTrue(File(resolution.path).canonicalFile != bundledFake.canonicalFile)
        }
    }

    fun testVerilatorResolverUsesConfiguredVerilatorPath() {
        val fake = writeExecutable(realTempDir, "fake-verilator")
        RtlumeSettings.getInstance().verilatorPath = fake.absolutePath

        assertEquals(RtlumeExecutablePathResolver.Resolution.Found(fake.absolutePath), RtlumeVerilatorPathResolver.resolve())
    }

    fun testVerilatorResolverMissingConfiguredPathIsNotFound() {
        val missing = File(realTempDir, "no-such-verilator").absolutePath
        RtlumeSettings.getInstance().verilatorPath = missing

        assertEquals(RtlumeExecutablePathResolver.Resolution.NotFound(missing), RtlumeVerilatorPathResolver.resolve())
    }

    fun testYosysResolverOptsOutOfBundled() {
        assertEquals("yosys", RtlumeYosysPathResolver.COMMAND)
        val bundledFake = writeExecutable(bundledDir, RtlumeYosysPathResolver.COMMAND)
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }
        RtlumeSettings.getInstance().yosysPath = ""

        val resolution = RtlumeYosysPathResolver.resolve()
        if (resolution is RtlumeExecutablePathResolver.Resolution.Found) {
            assertTrue(File(resolution.path).canonicalFile != bundledFake.canonicalFile)
        }
    }

    fun testYosysResolverUsesConfiguredYosysPath() {
        val fake = writeExecutable(realTempDir, "fake-yosys")
        RtlumeSettings.getInstance().yosysPath = fake.absolutePath

        assertEquals(RtlumeExecutablePathResolver.Resolution.Found(fake.absolutePath), RtlumeYosysPathResolver.resolve())
    }

    fun testYosysResolverMissingConfiguredPathIsNotFound() {
        val missing = File(realTempDir, "no-such-yosys").absolutePath
        RtlumeSettings.getInstance().yosysPath = missing

        assertEquals(RtlumeExecutablePathResolver.Resolution.NotFound(missing), RtlumeYosysPathResolver.resolve())
    }

    fun testDotResolverOptsOutOfBundled() {
        assertEquals("dot", RtlumeDotPathResolver.COMMAND)
        val bundledFake = writeExecutable(bundledDir, RtlumeDotPathResolver.COMMAND)
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }
        RtlumeSettings.getInstance().dotPath = ""

        val resolution = RtlumeDotPathResolver.resolve()
        if (resolution is RtlumeExecutablePathResolver.Resolution.Found) {
            assertTrue(File(resolution.path).canonicalFile != bundledFake.canonicalFile)
        }
    }

    fun testDotResolverUsesConfiguredDotPath() {
        val fake = writeExecutable(realTempDir, "fake-dot")
        RtlumeSettings.getInstance().dotPath = fake.absolutePath

        assertEquals(RtlumeExecutablePathResolver.Resolution.Found(fake.absolutePath), RtlumeDotPathResolver.resolve())
    }

    fun testDotResolverMissingConfiguredPathIsNotFound() {
        val missing = File(realTempDir, "no-such-dot").absolutePath
        RtlumeSettings.getInstance().dotPath = missing

        assertEquals(RtlumeExecutablePathResolver.Resolution.NotFound(missing), RtlumeDotPathResolver.resolve())
    }

    fun testMakeResolverOptsOutOfBundled() {
        assertEquals("make", RtlumeMakePathResolver.COMMAND)
        val bundledFake = writeExecutable(bundledDir, RtlumeMakePathResolver.COMMAND)
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }
        RtlumeSettings.getInstance().makePath = ""

        val resolution = RtlumeMakePathResolver.resolve()
        if (resolution is RtlumeExecutablePathResolver.Resolution.Found) {
            assertTrue(File(resolution.path).canonicalFile != bundledFake.canonicalFile)
        }
    }

    fun testMakeResolverFindsMakeOnPathWhenSettingIsEmpty() {
        RtlumeSettings.getInstance().makePath = ""

        val resolution = RtlumeMakePathResolver.resolve()

        assertTrue("make must be on PATH (dev/gate.sh requires it): $resolution", resolution is RtlumeExecutablePathResolver.Resolution.Found)
        assertEquals("make", File((resolution as RtlumeExecutablePathResolver.Resolution.Found).path).name)
    }

    fun testMakeResolverUsesConfiguredMakePath() {
        val fake = writeExecutable(realTempDir, "fake-make")
        RtlumeSettings.getInstance().makePath = fake.absolutePath

        assertEquals(RtlumeExecutablePathResolver.Resolution.Found(fake.absolutePath), RtlumeMakePathResolver.resolve())
    }

    fun testMakeResolverMissingConfiguredPathIsNotFound() {
        val missing = File(realTempDir, "no-such-make").absolutePath
        RtlumeSettings.getInstance().makePath = missing

        assertEquals(RtlumeExecutablePathResolver.Resolution.NotFound(missing), RtlumeMakePathResolver.resolve())
    }

    fun testCocotbConfigResolverOptsOutOfBundled() {
        assertEquals("cocotb-config", RtlumeCocotbConfigPathResolver.COMMAND)
        val bundledFake = writeExecutable(bundledDir, RtlumeCocotbConfigPathResolver.COMMAND)
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }
        RtlumeSettings.getInstance().cocotbConfigPath = ""

        val resolution = RtlumeCocotbConfigPathResolver.resolve()
        if (resolution is RtlumeExecutablePathResolver.Resolution.Found) {
            assertTrue(File(resolution.path).canonicalFile != bundledFake.canonicalFile)
        }
    }

    fun testCocotbConfigResolverUsesConfiguredPath() {
        val fake = writeExecutable(realTempDir, "fake-cocotb-config")
        RtlumeSettings.getInstance().cocotbConfigPath = fake.absolutePath

        assertEquals(RtlumeExecutablePathResolver.Resolution.Found(fake.absolutePath), RtlumeCocotbConfigPathResolver.resolve())
    }

    fun testCocotbConfigResolverMissingConfiguredPathIsNotFound() {
        val missing = File(realTempDir, "no-such-cocotb-config").absolutePath
        RtlumeSettings.getInstance().cocotbConfigPath = missing

        assertEquals(RtlumeExecutablePathResolver.Resolution.NotFound(missing), RtlumeCocotbConfigPathResolver.resolve())
    }

    fun testBenderResolverUsesConfiguredBenderPath() {
        val fake = writeExecutable(realTempDir, "fake-bender")
        RtlumeSettings.getInstance().benderPath = fake.absolutePath

        assertEquals(RtlumeExecutablePathResolver.Resolution.Found(fake.absolutePath), RtlumeBenderPathResolver.resolve())
    }

    fun testFusesocResolverUsesConfiguredFusesocPath() {
        val fake = writeExecutable(realTempDir, "fake-fusesoc")
        RtlumeSettings.getInstance().fusesocPath = fake.absolutePath

        assertEquals(RtlumeExecutablePathResolver.Resolution.Found(fake.absolutePath), RtlumeFusesocPathResolver.resolve())
    }

    fun testBenderResolverOptsOutOfBundled() {
        val bundledFake = writeExecutable(bundledDir, RtlumeBenderPathResolver.COMMAND)
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }
        RtlumeSettings.getInstance().benderPath = ""

        assertEquals("bender", RtlumeBenderPathResolver.COMMAND)
        val resolution = RtlumeBenderPathResolver.resolve()
        if (resolution is RtlumeExecutablePathResolver.Resolution.Found) {
            assertTrue(File(resolution.path).canonicalFile != bundledFake.canonicalFile)
        }
    }

    fun testBenderResolverMissingConfiguredPathIsNotFound() {
        val missing = File(realTempDir, "no-such-bender").absolutePath
        RtlumeSettings.getInstance().benderPath = missing

        assertEquals(RtlumeExecutablePathResolver.Resolution.NotFound(missing), RtlumeBenderPathResolver.resolve())
    }

    fun testFusesocResolverOptsOutOfBundled() {
        val bundledFake = writeExecutable(bundledDir, RtlumeFusesocPathResolver.COMMAND)
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }
        RtlumeSettings.getInstance().fusesocPath = ""

        assertEquals("fusesoc", RtlumeFusesocPathResolver.COMMAND)
        val resolution = RtlumeFusesocPathResolver.resolve()
        if (resolution is RtlumeExecutablePathResolver.Resolution.Found) {
            assertTrue(File(resolution.path).canonicalFile != bundledFake.canonicalFile)
        }
    }

    fun testFusesocResolverMissingConfiguredPathIsNotFound() {
        val missing = File(realTempDir, "no-such-fusesoc").absolutePath
        RtlumeSettings.getInstance().fusesocPath = missing

        assertEquals(RtlumeExecutablePathResolver.Resolution.NotFound(missing), RtlumeFusesocPathResolver.resolve())
    }

    fun testWaveformViewerOptsOutOfBundled() {
        // The name is on no PATH (Surfer itself may be installed), so if the
        // bundled fake were ever consulted, isAvailable would return true;
        // it must stay false, proving the bundled tier is never reached.
        writeExecutable(bundledDir, "rtlume-bundled-only-viewer")
        RtlumeExecutablePathResolver.bundledDirProvider = { bundledDir }

        assertFalse(RtlumeWaveformViewer.isAvailable("rtlume-bundled-only-viewer {}", projectRoot = null))
    }

    fun testProviderReturningNullFallsThroughToPath() {
        RtlumeExecutablePathResolver.bundledDirProvider = { null }

        val resolution = RtlumeExecutablePathResolver.resolve("sh", "", useBundled = true)
        assertTrue(resolution is RtlumeExecutablePathResolver.Resolution.Found)
    }
}
