package dev.rtlume.project.generator

import dev.rtlume.project.RtlumeFilelistGenerator
import dev.rtlume.project.RtlumeProjectSettings

/** PLAN.md §4 M18 C: real `bender` -> [GenerateTask] -> `.f` (paths with a space) -> real slang-server. */
class RtlumeRealBenderGenerateTest : RtlumeRealGenerateTestBase(RtlumeFilelistGenerator.BENDER) {

    private fun benderYml(extraFile: String = "") =
        "package:\n  name: probe\nsources:\n  - include_dirs: [\"inc dir\"]\n    defines: {RTLUME_GEN: 1}\n" +
            "    files: [rtl/leaf.sv, rtl/top.sv, rtl/e.vhd$extraFile]\n"

    fun testRealBenderChainReachesRealSlang() {
        startWithFixture()
        myFixture.addFileToProject("proj dir/Bender.yml", benderYml())
        val t = newTask(emptyList(), "", "")
        assertServerHasNoLeafYet()
        runTask(t)
        assertTrue(t.result.toString(), t.result is GenerateResult.Written)
        assertSuccessArtifacts("rtlume-bender.f", "RTLUME_GEN")
        assertServerElaboratesLeaf()
    }

    fun testRealBenderMissingFileFailsWithRealStderr() {
        startWithFixture()
        myFixture.addFileToProject("proj dir/Bender.yml", benderYml(", rtl/missing.sv"))
        val settings = RtlumeProjectSettings.getInstance(project)
        val buildFileBefore = settings.buildFile
        val sourceBefore = settings.compilationSource
        val t = newTask(emptyList(), "", "")
        val notes = collectNotifications { runTask(t) }
        assertToolFailure(t, "rtlume-bender.f", "doesn't exist", "missing.sv", notes)
        assertEquals(buildFileBefore, settings.buildFile)
        assertEquals(sourceBefore, settings.compilationSource)
    }
}
