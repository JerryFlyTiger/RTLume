package dev.rtlume.run.waveform

import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.testFramework.TestActionEvent
import dev.rtlume.RtlumePlatformTestCase

/** PLAN.md §4 M5c spec 5: "動作只在 .vcd/.fst 上啟用". */
class RtlumeOpenWaveformActionTest : RtlumePlatformTestCase() {

    private val action = RtlumeOpenWaveformAction()

    private fun updateFor(fileName: String, content: String = ""): Boolean {
        val file = myFixture.addFileToProject(fileName, content).virtualFile
        val context = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(CommonDataKeys.VIRTUAL_FILE, file)
            .build()
        val event = TestActionEvent.createTestEvent(action, context)
        action.update(event)
        return event.presentation.isEnabledAndVisible
    }

    fun testEnabledForVcd() {
        assertTrue(updateFor("wave.vcd"))
    }

    fun testEnabledForFst() {
        assertTrue(updateFor("wave.fst"))
    }

    fun testEnabledForUppercaseExtension() {
        assertTrue(updateFor("wave.VCD"))
    }

    fun testDisabledForUnrelatedFile() {
        assertFalse(updateFor("top.sv", "module top; endmodule\n"))
    }

    fun testDisabledWithNoFile() {
        val context = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).build()
        val event = TestActionEvent.createTestEvent(action, context)
        action.update(event)
        assertFalse(event.presentation.isEnabledAndVisible)
    }
}
