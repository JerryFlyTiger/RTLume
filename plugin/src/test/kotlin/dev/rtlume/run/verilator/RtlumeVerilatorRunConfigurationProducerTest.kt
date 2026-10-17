package dev.rtlume.run.verilator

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
import java.nio.file.Files
import java.nio.file.Path

/** PLAN.md M16-C2 (D8): verilator's producer, same three branches as iverilog's. */
class RtlumeVerilatorRunConfigurationProducerTest : RtlumePlatformTestCase() {

    private var tempDir: Path? = null

    override fun tearDown() {
        try {
            val settings = RtlumeProjectSettings.getInstance(project)
            settings.compilationSource = RtlumeCompilationSource.NONE
            settings.buildFile = ""
            tempDir?.toFile()?.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun nameLeaf(file: PsiFile, name: String): PsiElement {
        var leaf: PsiElement? = PsiTreeUtil.firstChild(file)
        while (leaf != null) {
            if (leaf.text == name && PsiTreeUtil.prevLeaf(leaf)?.let { it.text == " " } == true) return leaf
            leaf = PsiTreeUtil.nextLeaf(leaf)
        }
        error("no name token $name")
    }

    private fun configure(element: PsiElement): RtlumeVerilatorRunConfiguration {
        val from = RtlumeVerilatorRunConfigurationProducer().createConfigurationFromContext(ConfigurationContext(element))
        assertNotNull(from)
        val configuration = from!!.configuration
        assertSame(RtlumeVerilatorConfigurationType.getInstance(), configuration.factory)
        return configuration as RtlumeVerilatorRunConfiguration
    }

    fun testModuleNameTokenPinsTopModule() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val leaf = nameLeaf(file, "tb")
        val configuration = configure(leaf)
        assertEquals("tb", configuration.topModule)
        assertEquals("tb (Verilator)", configuration.name)
        assertEquals(mutableListOf(file.virtualFile.path), configuration.sourceFiles)
        assertEquals("", configuration.filelistPath)
        assertEquals(file.virtualFile.parent.path, configuration.workingDirectory)
        assertTrue(RtlumeVerilatorRunConfigurationProducer().isConfigurationFromContext(configuration, ConfigurationContext(leaf)))
    }

    fun testModuleInBuildFileUsesFilelistMode() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val dir = Files.createTempDirectory("rtlume-m16-c2").toRealPath()
        tempDir = dir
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
        assertEquals("tb (Verilator)", configuration.name)
        assertTrue(RtlumeVerilatorRunConfigurationProducer().isConfigurationFromContext(configuration, ConfigurationContext(leaf)))
    }

    fun testFilelistFile() {
        val file = myFixture.addFileToProject("build.f", "top.sv\n")
        val context = ConfigurationContext(file)
        val producer = RtlumeVerilatorRunConfigurationProducer()
        val configuration = configure(file)
        assertEquals(file.virtualFile.path, configuration.filelistPath)
        assertTrue(configuration.sourceFiles.isEmpty())
        assertEquals(file.virtualFile.parent.path, configuration.workingDirectory)
        assertEquals("build.f (Verilator)", configuration.name)
        assertTrue(producer.isConfigurationFromContext(configuration, context))
    }

    fun testSourceFile() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val context = ConfigurationContext(file)
        val producer = RtlumeVerilatorRunConfigurationProducer()
        val configuration = configure(file)
        assertEquals(mutableListOf(file.virtualFile.path), configuration.sourceFiles)
        assertEquals("", configuration.filelistPath)
        assertEquals(file.virtualFile.parent.path, configuration.workingDirectory)
        assertEquals("tb.sv (Verilator)", configuration.name)
        assertTrue(producer.isConfigurationFromContext(configuration, context))
    }

    fun testUnrelatedFileTypeIsNotConfigured() {
        val file = myFixture.addFileToProject("notes.txt", "hello\n")
        assertNull(RtlumeVerilatorRunConfigurationProducer().createConfigurationFromContext(ConfigurationContext(file)))
    }

    fun testSameContextOffersBothSimulatorsIverilogFirst() {
        val file = myFixture.addFileToProject("build.f", "top.sv\n")
        val configs = ConfigurationContext(file).configurationsFromContext.orEmpty().map { it.configuration }
        val types = configs.map { it.factory }
        assertEquals(
            listOf<Any>(RtlumeIverilogConfigurationType.getInstance(), RtlumeVerilatorConfigurationType.getInstance()),
            types.filter { it === RtlumeIverilogConfigurationType.getInstance() || it === RtlumeVerilatorConfigurationType.getInstance() },
        )
        assertEquals("build.f", configs.first { it is RtlumeIverilogRunConfiguration }.name)
        assertEquals("build.f (Verilator)", configs.first { it is RtlumeVerilatorRunConfiguration }.name)
    }

    fun testIverilogConfigurationIsNotClaimedByVerilatorProducer() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val context = ConfigurationContext(file)
        val iverilogProducer = RtlumeIverilogRunConfigurationProducer()
        val iverilog = iverilogProducer.createConfigurationFromContext(context)!!
        assertTrue(iverilog.configuration is RtlumeIverilogRunConfiguration)
        val runManager = RunManager.getInstance(project) as RunManagerImpl
        runManager.setTemporaryConfiguration(iverilog.configurationSettings)
        try {
            assertNotNull(iverilogProducer.findExistingConfiguration(context))
            assertNull(RtlumeVerilatorRunConfigurationProducer().findExistingConfiguration(context))
        } finally {
            runManager.removeConfiguration(iverilog.configurationSettings)
        }
    }
}
