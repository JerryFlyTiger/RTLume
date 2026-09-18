package dev.rtlume.run.waveform

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.vfs.VirtualFile

/**
 * "Open Waveform" (PLAN.md §4 M5c spec 3): registered on the project view
 * and editor popup menus, enabled only for `.vcd`/`.fst` files (spec 5:
 * "動作只在 .vcd/.fst 上啟用"). All the actual viewer-selection/fallback logic
 * lives in [RtlumeWaveformOpener] so it can be tested without going through
 * action infrastructure.
 */
class RtlumeOpenWaveformAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && isWaveformFile(virtualFile(e))
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = virtualFile(e) ?: return
        RtlumeWaveformOpener.openWaveform(project, file.path)
    }

    private fun virtualFile(e: AnActionEvent): VirtualFile? = e.getData(CommonDataKeys.VIRTUAL_FILE)

    private fun isWaveformFile(file: VirtualFile?): Boolean {
        if (file == null || file.isDirectory) return false
        val extension = file.extension?.lowercase() ?: return false
        return extension == "vcd" || extension == "fst"
    }
}
