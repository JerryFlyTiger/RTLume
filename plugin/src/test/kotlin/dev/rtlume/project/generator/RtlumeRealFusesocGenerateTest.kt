package dev.rtlume.project.generator

import dev.rtlume.project.RtlumeFilelistGenerator
import dev.rtlume.project.RtlumeProjectSettings

/** PLAN.md §4 M18 C: real `fusesoc` -> [GenerateTask] -> `.f` (paths with a space) -> real slang-server. */
class RtlumeRealFusesocGenerateTest : RtlumeRealGenerateTestBase(RtlumeFilelistGenerator.FUSESOC) {

    private val core = """
        CAPI=2:
        name: ::probe:0.1
        filesets:
          rtl:
            files:
              - "inc dir/defs.svh": {is_include_file: true}
              - rtl/leaf.sv
              - rtl/top.sv
              - rtl/e.vhd: {file_type: vhdlSource}
            file_type: systemVerilogSource
        parameters:
          RTLUME_GEN: {datatype: int, paramtype: vlogdefine, default: 1}
        targets:
          sim:
            filesets: [rtl]
            toplevel: top
            parameters: [RTLUME_GEN]
    """.trimIndent() + "\n"

    fun testRealFusesocChainReachesRealSlang() {
        startWithFixture()
        myFixture.addFileToProject("proj dir/probe.core", core)
        val t = newTask(emptyList(), "::probe:0.1", "sim")
        assertServerHasNoLeafYet()
        runTask(t)
        assertTrue(t.result.toString(), t.result is GenerateResult.Written)
        assertSuccessArtifacts("rtlume-fusesoc.f", "RTLUME_GEN")
        assertServerElaboratesLeaf()
    }

    fun testRealFusesocUnknownTargetFailsWithRealStderr() {
        startWithFixture()
        myFixture.addFileToProject("proj dir/probe.core", core)
        val settings = RtlumeProjectSettings.getInstance(project)
        val buildFileBefore = settings.buildFile
        val sourceBefore = settings.compilationSource
        val t = newTask(emptyList(), "::probe:0.1", "nosuch")
        val notes = collectNotifications { runTask(t) }
        assertToolFailure(t, "rtlume-fusesoc.f", "has no target", "nosuch", notes)
        assertEquals(buildFileBefore, settings.buildFile)
        assertEquals(sourceBefore, settings.compilationSource)
    }
}
