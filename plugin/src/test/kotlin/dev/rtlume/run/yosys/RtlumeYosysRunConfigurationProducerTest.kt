package dev.rtlume.run.yosys

import com.intellij.execution.RunManager
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.impl.RunManagerImpl
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.run.iverilog.RtlumeIverilogConfigurationType
import dev.rtlume.run.iverilog.RtlumeIverilogRunConfiguration
import dev.rtlume.run.iverilog.RtlumeIverilogRunConfigurationProducer
import dev.rtlume.run.verilator.RtlumeVerilatorConfigurationType
import dev.rtlume.run.verilator.RtlumeVerilatorRunConfiguration
import dev.rtlume.run.verilator.RtlumeVerilatorRunConfigurationProducer
import java.nio.file.Files
import java.nio.file.Path

/** PLAN.md M20: yosys's producer, same three branches as iverilog's. */
class RtlumeYosysRunConfigurationProducerTest : RtlumePlatformTestCase() {

    private var tempDir: Path? = null

    override fun tearDown() {
        var failure: Throwable? = null
        fun record(t: Throwable) {
            failure?.addSuppressed(t) ?: run { failure = t }
        }
        try {
            val settings = RtlumeProjectSettings.getInstance(project)
            settings.compilationSource = RtlumeCompilationSource.NONE
            settings.buildFile = ""
        } catch (t: Throwable) {
            record(t)
        } finally {
            try {
                tempDir?.let { dir ->
                    if (!dir.toFile().deleteRecursively() || Files.exists(dir)) {
                        record(AssertionError("couldn't delete $dir"))
                    }
                }
            } catch (t: Throwable) {
                record(t)
            } finally {
                try {
                    super.tearDown()
                } catch (t: Throwable) {
                    record(t)
                }
            }
        }
        failure?.let { throw it }
    }

    private fun nameLeaf(file: PsiFile, name: String): PsiElement {
        var leaf: PsiElement? = PsiTreeUtil.firstChild(file)
        while (leaf != null) {
            if (leaf.text == name && PsiTreeUtil.prevLeaf(leaf)?.let { it.text == " " } == true) return leaf
            leaf = PsiTreeUtil.nextLeaf(leaf)
        }
        error("no name token $name")
    }

    private fun configure(element: PsiElement): RtlumeYosysRunConfiguration {
        val from = RtlumeYosysRunConfigurationProducer().createConfigurationFromContext(ConfigurationContext(element))
        assertNotNull(from)
        val configuration = from!!.configuration
        assertSame(RtlumeYosysConfigurationType.getInstance(), configuration.factory)
        return configuration as RtlumeYosysRunConfiguration
    }

    fun testModuleNameTokenPinsTopModule() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val leaf = nameLeaf(file, "tb")
        val configuration = configure(leaf)
        assertEquals("tb", configuration.topModule)
        assertEquals("tb (Yosys)", configuration.name)
        assertEquals(mutableListOf(file.virtualFile.path), configuration.sourceFiles)
        assertEquals("", configuration.filelistPath)
        assertEquals(file.virtualFile.parent.path, configuration.workingDirectory)
        assertTrue(RtlumeYosysRunConfigurationProducer().isConfigurationFromContext(configuration, ConfigurationContext(leaf)))
    }

    fun testModuleInBuildFileUsesFilelistMode() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val created = Files.createTempDirectory("rtlume-m20-b2b")
        tempDir = created
        val dir = created.toRealPath()
        val f = dir.resolve("build.f")
        Files.writeString(f, "${file.virtualFile.path}\n")
        val settings = RtlumeProjectSettings.getInstance(project)
        settings.buildFile = f.toString()
        settings.compilationSource = RtlumeCompilationSource.BUILD_FILE

        val leaf = nameLeaf(file, "tb")
        val configuration = configure(leaf)
        assertEquals(f.toString(), configuration.filelistPath)
        assertEquals(dir.toString(), configuration.workingDirectory)
        assertTrue(configuration.sourceFiles.isEmpty())
        assertEquals("tb", configuration.topModule)
        assertEquals("tb (Yosys)", configuration.name)
        assertTrue(RtlumeYosysRunConfigurationProducer().isConfigurationFromContext(configuration, ConfigurationContext(leaf)))
    }

    fun testFilelistFile() {
        val file = myFixture.addFileToProject("build.f", "top.sv\n")
        val context = ConfigurationContext(file)
        val producer = RtlumeYosysRunConfigurationProducer()
        val configuration = configure(file)
        assertEquals(file.virtualFile.path, configuration.filelistPath)
        assertTrue(configuration.sourceFiles.isEmpty())
        assertEquals(file.virtualFile.parent.path, configuration.workingDirectory)
        assertEquals("build.f (Yosys)", configuration.name)
        assertTrue(producer.isConfigurationFromContext(configuration, context))
    }

    fun testSourceFile() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val context = ConfigurationContext(file)
        val producer = RtlumeYosysRunConfigurationProducer()
        val configuration = configure(file)
        assertEquals(mutableListOf(file.virtualFile.path), configuration.sourceFiles)
        assertEquals("", configuration.filelistPath)
        assertEquals(file.virtualFile.parent.path, configuration.workingDirectory)
        assertEquals("tb.sv (Yosys)", configuration.name)
        assertTrue(producer.isConfigurationFromContext(configuration, context))
    }

    fun testUnrelatedFileTypeIsNotConfigured() {
        val file = myFixture.addFileToProject("notes.txt", "hello\n")
        assertNull(RtlumeYosysRunConfigurationProducer().createConfigurationFromContext(ConfigurationContext(file)))
    }

    fun testSameContextOffersAllThreeIverilogVerilatorYosys() {
        val file = myFixture.addFileToProject("build.f", "top.sv\n")
        val configs = ConfigurationContext(file).configurationsFromContext.orEmpty().map { it.configuration }
        val ours = listOf<Any>(
            RtlumeIverilogConfigurationType.getInstance(),
            RtlumeVerilatorConfigurationType.getInstance(),
            RtlumeYosysConfigurationType.getInstance(),
        )
        assertEquals(ours, configs.map { it.factory }.filter { f -> ours.any { it === f } })
        assertEquals("build.f", configs.first { it is RtlumeIverilogRunConfiguration }.name)
        assertEquals("build.f (Verilator)", configs.first { it is RtlumeVerilatorRunConfiguration }.name)
        assertEquals("build.f (Yosys)", configs.first { it is RtlumeYosysRunConfiguration }.name)
    }

    fun testOtherSimulatorsConfigurationsAreNotClaimedByYosysProducer() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val context = ConfigurationContext(file)
        val runManager = RunManager.getInstance(project) as RunManagerImpl
        val iverilogProducer = RtlumeIverilogRunConfigurationProducer()
        val verilatorProducer = RtlumeVerilatorRunConfigurationProducer()
        val iverilog = iverilogProducer.createConfigurationFromContext(context)!!
        val verilator = verilatorProducer.createConfigurationFromContext(context)!!
        assertTrue(iverilog.configuration is RtlumeIverilogRunConfiguration)
        assertTrue(verilator.configuration is RtlumeVerilatorRunConfiguration)
        runManager.setTemporaryConfiguration(iverilog.configurationSettings)
        runManager.setTemporaryConfiguration(verilator.configurationSettings)
        try {
            assertNotNull(iverilogProducer.findExistingConfiguration(context))
            assertNotNull(verilatorProducer.findExistingConfiguration(context))
            assertNull(RtlumeYosysRunConfigurationProducer().findExistingConfiguration(context))
        } finally {
            runManager.removeConfiguration(iverilog.configurationSettings)
            runManager.removeConfiguration(verilator.configurationSettings)
        }
    }

    fun testYosysConfigurationIsNotClaimedByOtherProducers() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val context = ConfigurationContext(file)
        val yosysProducer = RtlumeYosysRunConfigurationProducer()
        val yosys = yosysProducer.createConfigurationFromContext(context)!!
        val runManager = RunManager.getInstance(project) as RunManagerImpl
        runManager.setTemporaryConfiguration(yosys.configurationSettings)
        try {
            assertNotNull(yosysProducer.findExistingConfiguration(context))
            assertNull(RtlumeIverilogRunConfigurationProducer().findExistingConfiguration(context))
            assertNull(RtlumeVerilatorRunConfigurationProducer().findExistingConfiguration(context))
        } finally {
            runManager.removeConfiguration(yosys.configurationSettings)
        }
    }
}
