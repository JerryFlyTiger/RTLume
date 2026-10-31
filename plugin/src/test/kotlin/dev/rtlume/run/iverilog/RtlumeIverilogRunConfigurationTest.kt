package dev.rtlume.run.iverilog

import com.intellij.execution.configurations.RuntimeConfigurationError
import dev.rtlume.RtlumePlatformTestCase
import org.jdom.Element
import java.nio.file.Files
import java.nio.file.Path

/**
 * PLAN.md §4 M5b spec 6's "options 序列化往返" and [RtlumeIverilogRunConfiguration.checkConfiguration]
 * validation (spec 2's "二擇一").
 */
class RtlumeIverilogRunConfigurationTest : RtlumePlatformTestCase() {

    private val tempDirs = mutableListOf<Path>()

    override fun tearDown() {
        var failure: Throwable? = null
        try {
            for (dir in tempDirs) {
                if (!dir.toFile().deleteRecursively() || Files.exists(dir)) {
                    failure = AssertionError("couldn't delete $dir")
                }
            }
        } finally {
            try {
                super.tearDown()
            } catch (t: Throwable) {
                failure?.addSuppressed(t) ?: run { failure = t }
            }
        }
        failure?.let { throw it }
    }

    private fun newTempDir(prefix: String): Path = Files.createTempDirectory(prefix).also { tempDirs.add(it) }

    private fun newConfiguration(): RtlumeIverilogRunConfiguration =
        RtlumeIverilogRunConfiguration(project, RtlumeIverilogConfigurationType.getInstance(), "test")

    fun testOptionsRoundTripThroughXmlSerialization() {
        val original = newConfiguration()
        original.filelistPath = "/proj/build.f"
        original.sourceFiles = mutableListOf()
        original.topModule = "tb_top"
        original.workingDirectory = "/proj"
        original.enableSv2012 = false
        original.extraIverilogArgs = "-Wall"
        original.extraVvpArgs = "+seed=1"

        val element = Element("configuration")
        original.writeExternal(element)

        val restored = newConfiguration()
        restored.readExternal(element)

        assertEquals(original.filelistPath, restored.filelistPath)
        assertEquals(original.sourceFiles, restored.sourceFiles)
        assertEquals(original.topModule, restored.topModule)
        assertEquals(original.workingDirectory, restored.workingDirectory)
        assertEquals(original.enableSv2012, restored.enableSv2012)
        assertEquals(original.extraIverilogArgs, restored.extraIverilogArgs)
        assertEquals(original.extraVvpArgs, restored.extraVvpArgs)
    }

    fun testOptionsRoundTripWithSourceFiles() {
        val original = newConfiguration()
        original.sourceFiles = mutableListOf("/proj/a.sv", "/proj/b.sv")

        val element = Element("configuration")
        original.writeExternal(element)

        val restored = newConfiguration()
        restored.readExternal(element)

        assertEquals(original.sourceFiles, restored.sourceFiles)
        assertEquals("", restored.filelistPath)
    }

    fun testCheckConfigurationRejectsNeitherFilelistNorSourceFiles() {
        val configuration = newConfiguration()
        configuration.workingDirectory = newTempDir("rtlume-check-test").toString()
        try {
            configuration.checkConfiguration()
            fail("expected RuntimeConfigurationError")
        } catch (e: RuntimeConfigurationError) {
            // expected
        }
    }

    fun testCheckConfigurationRejectsBothFilelistAndSourceFiles() {
        val configuration = newConfiguration()
        val dir = newTempDir("rtlume-check-test")
        val filelist = dir.resolve("build.f")
        Files.writeString(filelist, "")
        configuration.filelistPath = filelist.toString()
        configuration.sourceFiles = mutableListOf(filelist.toString())
        configuration.workingDirectory = dir.toString()
        try {
            configuration.checkConfiguration()
            fail("expected RuntimeConfigurationError")
        } catch (e: RuntimeConfigurationError) {
            // expected
        }
    }

    fun testCheckConfigurationAcceptsFilelistAlone() {
        val configuration = newConfiguration()
        val dir = newTempDir("rtlume-check-test")
        val filelist = dir.resolve("build.f")
        Files.writeString(filelist, "")
        configuration.filelistPath = filelist.toString()
        configuration.workingDirectory = dir.toString()
        configuration.checkConfiguration() // must not throw
    }

    fun testCheckConfigurationRejectsMissingFilelist() {
        val configuration = newConfiguration()
        configuration.filelistPath = "/no/such/build.f"
        configuration.workingDirectory = newTempDir("rtlume-check-test").toString()
        try {
            configuration.checkConfiguration()
            fail("expected RuntimeConfigurationError")
        } catch (e: RuntimeConfigurationError) {
            // expected
        }
    }

    fun testCheckConfigurationResolvesRelativeSourceFileAgainstWorkingDirectory() {
        val configuration = newConfiguration()
        val dir = newTempDir("rtlume-check-test")
        Files.writeString(dir.resolve("rel_a.sv"), "")
        configuration.sourceFiles = mutableListOf("rel_a.sv")
        configuration.workingDirectory = dir.toString()
        configuration.checkConfiguration() // must not throw
    }

    fun testCheckConfigurationResolvesRelativeFilelistAgainstWorkingDirectory() {
        val configuration = newConfiguration()
        val dir = newTempDir("rtlume-check-test")
        Files.writeString(dir.resolve("rel_build.f"), "")
        configuration.filelistPath = "rel_build.f"
        configuration.workingDirectory = dir.toString()
        configuration.checkConfiguration() // must not throw
    }

    fun testCheckConfigurationReportsMissingWorkingDirectoryFirst() {
        val configuration = newConfiguration()
        configuration.sourceFiles = mutableListOf("rel_a.sv")
        configuration.workingDirectory = "/no/such/rtlume-workdir"
        assertRejectedWith(configuration, "Working directory")
    }

    fun testCheckConfigurationReportsWorkingDirectoryBeforeMissingRelativeFilelist() {
        val configuration = newConfiguration()
        configuration.filelistPath = "rel/missing.f"
        configuration.workingDirectory = "/no/such/rtlume-workdir"
        assertRejectedWith(configuration, "Working directory")
    }

    fun testCheckConfigurationRejectsRelativePathThatOnlyExistsInJvmCwd() {
        // The JVM cwd (the Gradle test worker's project dir) has build.gradle.kts,
        // but the configured working directory doesn't.
        val jvmCwdFile = java.nio.file.Path.of("").toAbsolutePath().resolve("build.gradle.kts")
        assertTrue("precondition: $jvmCwdFile exists", Files.isRegularFile(jvmCwdFile))
        val workDir = newTempDir("rtlume-check-test").toString()
        val bySource = newConfiguration()
        bySource.sourceFiles = mutableListOf("build.gradle.kts")
        bySource.workingDirectory = workDir
        assertRejectedWith(bySource, "build.gradle.kts")
        val byFilelist = newConfiguration()
        byFilelist.filelistPath = "build.gradle.kts"
        byFilelist.workingDirectory = workDir
        assertRejectedWith(byFilelist, "build.gradle.kts")
    }

    private fun assertRejectedWith(configuration: RtlumeIverilogRunConfiguration, expected: String) {
        try {
            configuration.checkConfiguration()
            fail("expected RuntimeConfigurationError")
        } catch (e: RuntimeConfigurationError) {
            val msg = e.localizedMessage.orEmpty()
            assertTrue(msg, msg.contains(expected))
        }
    }
}
