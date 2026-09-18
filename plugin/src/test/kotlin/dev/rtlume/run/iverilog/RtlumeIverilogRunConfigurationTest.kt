package dev.rtlume.run.iverilog

import com.intellij.execution.configurations.RuntimeConfigurationError
import dev.rtlume.RtlumePlatformTestCase
import org.jdom.Element
import java.nio.file.Files

/**
 * PLAN.md §4 M5b spec 6's "options 序列化往返" and [RtlumeIverilogRunConfiguration.checkConfiguration]
 * validation (spec 2's "二擇一").
 */
class RtlumeIverilogRunConfigurationTest : RtlumePlatformTestCase() {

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
        configuration.workingDirectory = Files.createTempDirectory("rtlume-check-test").toString()
        try {
            configuration.checkConfiguration()
            fail("expected RuntimeConfigurationError")
        } catch (e: RuntimeConfigurationError) {
            // expected
        }
    }

    fun testCheckConfigurationRejectsBothFilelistAndSourceFiles() {
        val configuration = newConfiguration()
        val dir = Files.createTempDirectory("rtlume-check-test")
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
        val dir = Files.createTempDirectory("rtlume-check-test")
        val filelist = dir.resolve("build.f")
        Files.writeString(filelist, "")
        configuration.filelistPath = filelist.toString()
        configuration.workingDirectory = dir.toString()
        configuration.checkConfiguration() // must not throw
    }

    fun testCheckConfigurationRejectsMissingFilelist() {
        val configuration = newConfiguration()
        configuration.filelistPath = "/no/such/build.f"
        configuration.workingDirectory = Files.createTempDirectory("rtlume-check-test").toString()
        try {
            configuration.checkConfiguration()
            fail("expected RuntimeConfigurationError")
        } catch (e: RuntimeConfigurationError) {
            // expected
        }
    }
}
