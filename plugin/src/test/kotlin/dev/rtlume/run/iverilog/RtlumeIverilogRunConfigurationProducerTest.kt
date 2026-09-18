package dev.rtlume.run.iverilog

import com.intellij.execution.actions.ConfigurationContext
import dev.rtlume.RtlumePlatformTestCase

/**
 * PLAN.md §4 M5b spec 6's "右鍵建立：.f 與原始碼檔各一條".
 */
class RtlumeIverilogRunConfigurationProducerTest : RtlumePlatformTestCase() {

    fun testSetupFromFilelistFile() {
        val file = myFixture.addFileToProject("build.f", "top.sv\n")
        val context = ConfigurationContext(file)

        val producer = RtlumeIverilogRunConfigurationProducer()
        val fromContext = producer.createConfigurationFromContext(context)
        assertNotNull(fromContext)

        val configuration = fromContext!!.configuration as RtlumeIverilogRunConfiguration
        assertEquals(file.virtualFile.path, configuration.filelistPath)
        assertTrue(configuration.sourceFiles.isEmpty())
        assertTrue(producer.isConfigurationFromContext(configuration, context))
    }

    fun testSetupFromSourceFile() {
        val file = myFixture.addFileToProject("tb.sv", "module tb;\nendmodule\n")
        val context = ConfigurationContext(file)

        val producer = RtlumeIverilogRunConfigurationProducer()
        val fromContext = producer.createConfigurationFromContext(context)
        assertNotNull(fromContext)

        val configuration = fromContext!!.configuration as RtlumeIverilogRunConfiguration
        assertEquals(mutableListOf(file.virtualFile.path), configuration.sourceFiles)
        assertEquals("", configuration.filelistPath)
        assertTrue(producer.isConfigurationFromContext(configuration, context))
    }

    fun testUnrelatedFileTypeIsNotConfigured() {
        val file = myFixture.addFileToProject("notes.txt", "hello\n")
        val context = ConfigurationContext(file)

        val producer = RtlumeIverilogRunConfigurationProducer()
        assertNull(producer.createConfigurationFromContext(context))
    }
}
