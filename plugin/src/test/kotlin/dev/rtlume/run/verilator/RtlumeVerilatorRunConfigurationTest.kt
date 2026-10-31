package dev.rtlume.run.verilator

import com.intellij.execution.configurations.RuntimeConfigurationError
import dev.rtlume.RtlumePlatformTestCase
import org.jdom.Element
import java.nio.file.Files
import java.nio.file.Path

/** PLAN.md M16 D2: options round trip and [RtlumeVerilatorRunConfiguration.checkConfiguration]. */
class RtlumeVerilatorRunConfigurationTest : RtlumePlatformTestCase() {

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

    private fun newTempDir(): Path = Files.createTempDirectory("rtlume-vcheck").also { tempDirs.add(it) }

    private fun newConfiguration(): RtlumeVerilatorRunConfiguration =
        RtlumeVerilatorRunConfiguration(project, RtlumeVerilatorConfigurationType.getInstance(), "test")

    private fun assertRejected(configuration: RtlumeVerilatorRunConfiguration) {
        try {
            configuration.checkConfiguration()
            fail("expected RuntimeConfigurationError")
        } catch (e: RuntimeConfigurationError) {
            // expected
        }
    }

    fun testTypeIdAndDisplayName() {
        val type = RtlumeVerilatorConfigurationType.getInstance()
        assertEquals("RtlumeVerilatorConfigurationType", type.id)
        assertEquals("Verilator", type.displayName)
    }

    fun testDefaults() {
        val c = newConfiguration()
        assertFalse(c.warningsFatal)
        assertTrue(c.traceEnabled)
        assertEquals("", c.filelistPath)
        assertTrue(c.sourceFiles.isEmpty())
        assertEquals("", c.extraVerilatorArgs)
        assertEquals("", c.extraSimulationArgs)
        assertEquals(project.basePath ?: ".", c.effectiveWorkingDirectory())
    }

    fun testDefaultsSurviveXmlRoundTrip() {
        val element = Element("configuration")
        newConfiguration().writeExternal(element)
        val restored = newConfiguration()
        restored.readExternal(element)
        assertFalse(restored.warningsFatal)
        assertTrue(restored.traceEnabled)
    }

    fun testOptionsRoundTripThroughXmlSerialization() {
        val original = newConfiguration()
        original.filelistPath = "/proj/build.f"
        original.topModule = "tb_top"
        original.workingDirectory = "/proj"
        original.warningsFatal = true
        original.traceEnabled = false
        original.extraVerilatorArgs = "-Wall"
        original.extraSimulationArgs = "+seed=1"

        val element = Element("configuration")
        original.writeExternal(element)
        val restored = newConfiguration()
        restored.readExternal(element)

        assertEquals("/proj/build.f", restored.filelistPath)
        assertEquals("tb_top", restored.topModule)
        assertEquals("/proj", restored.workingDirectory)
        assertTrue(restored.warningsFatal)
        assertFalse(restored.traceEnabled)
        assertEquals("-Wall", restored.extraVerilatorArgs)
        assertEquals("+seed=1", restored.extraSimulationArgs)

        // The serialized form must carry each @OptionTag name (the on-disk contract).
        val xml = org.jdom.output.XMLOutputter().outputString(element)
        for (tag in listOf(
            "FILELIST_PATH", "TOP_MODULE", "WORKING_DIRECTORY", "WARNINGS_FATAL",
            "TRACE_ENABLED", "EXTRA_VERILATOR_ARGS", "EXTRA_SIMULATION_ARGS",
        )) {
            assertTrue("missing $tag in $xml", xml.contains("\"$tag\""))
        }
    }

    fun testOptionsRoundTripWithSourceFiles() {
        val original = newConfiguration()
        original.sourceFiles = mutableListOf("/proj/a.sv", "/proj/b.sv")
        val element = Element("configuration")
        original.writeExternal(element)
        assertTrue(org.jdom.output.XMLOutputter().outputString(element).contains("\"SOURCE_FILES\""))
        val restored = newConfiguration()
        restored.readExternal(element)
        assertEquals(listOf("/proj/a.sv", "/proj/b.sv"), restored.sourceFiles)
        assertEquals("", restored.filelistPath)
    }

    fun testCheckConfigurationRejectsNeitherFilelistNorSourceFiles() {
        val c = newConfiguration()
        c.workingDirectory = newTempDir().toString()
        assertRejected(c)
    }

    fun testCheckConfigurationRejectsBoth() {
        val c = newConfiguration()
        val dir = newTempDir()
        val f = dir.resolve("build.f")
        Files.writeString(f, "")
        c.filelistPath = f.toString()
        c.sourceFiles = mutableListOf(f.toString())
        c.workingDirectory = dir.toString()
        assertRejected(c)
    }

    fun testCheckConfigurationAcceptsFilelistAlone() {
        val c = newConfiguration()
        val dir = newTempDir()
        val f = dir.resolve("build.f")
        Files.writeString(f, "")
        c.filelistPath = f.toString()
        c.workingDirectory = dir.toString()
        c.checkConfiguration()
    }

    fun testCheckConfigurationAcceptsSourceFilesAlone() {
        val c = newConfiguration()
        val dir = newTempDir()
        val f = dir.resolve("a.sv")
        Files.writeString(f, "")
        c.sourceFiles = mutableListOf(f.toString())
        c.workingDirectory = dir.toString()
        c.checkConfiguration()
    }

    fun testCheckConfigurationRejectsMissingFilelist() {
        val c = newConfiguration()
        c.filelistPath = "/no/such/build.f"
        c.workingDirectory = newTempDir().toString()
        assertRejected(c)
    }

    fun testCheckConfigurationRejectsMissingSourceFile() {
        val c = newConfiguration()
        c.sourceFiles = mutableListOf("/no/such/a.sv")
        c.workingDirectory = newTempDir().toString()
        assertRejected(c)
    }

    fun testCheckConfigurationRejectsMissingWorkingDirectory() {
        val c = newConfiguration()
        val dir = newTempDir()
        val f = dir.resolve("a.sv")
        Files.writeString(f, "")
        c.sourceFiles = mutableListOf(f.toString())
        c.workingDirectory = "/no/such/dir"
        assertRejected(c)
    }

    fun testCheckConfigurationReportsWorkingDirectoryBeforeMissingRelativeSource() {
        val c = newConfiguration()
        c.sourceFiles = mutableListOf("rel/missing.sv")
        c.workingDirectory = "/no/such/dir"
        try {
            c.checkConfiguration()
            fail("expected RuntimeConfigurationError")
        } catch (e: RuntimeConfigurationError) {
            val msg = e.localizedMessage.orEmpty()
            assertTrue(msg, msg.contains("Working directory \"/no/such/dir\" doesn't exist."))
        }
    }

    fun testCheckConfigurationReportsWorkingDirectoryBeforeMissingRelativeFilelist() {
        val c = newConfiguration()
        c.filelistPath = "rel/missing.f"
        c.workingDirectory = "/no/such/dir"
        try {
            c.checkConfiguration()
            fail("expected RuntimeConfigurationError")
        } catch (e: RuntimeConfigurationError) {
            val msg = e.localizedMessage.orEmpty()
            assertTrue(msg, msg.contains("Working directory \"/no/such/dir\" doesn't exist."))
        }
    }

    fun testCheckConfigurationResolvesRelativeSourceAgainstWorkingDirectory() {
        val c = newConfiguration()
        val dir = newTempDir()
        Files.writeString(dir.resolve("rel_a.sv"), "")
        c.sourceFiles = mutableListOf("rel_a.sv")
        c.workingDirectory = dir.toString()
        c.checkConfiguration()
    }

    fun testCheckConfigurationResolvesRelativeFilelistAgainstWorkingDirectory() {
        val c = newConfiguration()
        val dir = newTempDir()
        Files.writeString(dir.resolve("rel_build.f"), "")
        c.filelistPath = "rel_build.f"
        c.workingDirectory = dir.toString()
        c.checkConfiguration()
    }

    fun testCheckConfigurationRejectsRelativePathThatOnlyExistsInJvmCwd() {
        // The JVM cwd (the Gradle test worker's project dir) has build.gradle.kts,
        // but the configured working directory doesn't.
        val jvmCwdFile = java.nio.file.Path.of("").toAbsolutePath().resolve("build.gradle.kts")
        assertTrue("precondition: $jvmCwdFile exists", Files.isRegularFile(jvmCwdFile))
        val c = newConfiguration()
        c.sourceFiles = mutableListOf("build.gradle.kts")
        c.workingDirectory = newTempDir().toString()
        assertRejected(c)
        val c2 = newConfiguration()
        c2.filelistPath = "build.gradle.kts"
        c2.workingDirectory = c.workingDirectory
        assertRejected(c2)
    }
}
