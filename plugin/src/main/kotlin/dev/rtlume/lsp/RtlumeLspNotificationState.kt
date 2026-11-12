package dev.rtlume.lsp

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks which "can't start slang-server" notifications a project has
 * already seen, so PLAN.md §4 M2 spec 2's "同一個專案同一個原因只跳一次，
 * 設定變更後重置" holds: [RtlumeSettingsConfigurable.apply][dev.rtlume.settings.RtlumeSettingsConfigurable.apply]
 * calls [reset] so a fix (or a new problem) is eligible to notify again.
 * Shutdown-unexpectedly dedup does *not* use this service - it's per
 * [RtlumeLspClientDescriptor] instance instead, see that class's KDoc.
 */
@Service(Service.Level.PROJECT)
class RtlumeLspNotificationState {

    private val shownReasons = ConcurrentHashMap.newKeySet<String>()

    /** Returns true the first time a given [reason] is asked about since the last [reset]. */
    fun shouldNotify(reason: String): Boolean = shownReasons.add(reason)

    /** Only for [RtlumeLspNotifications], to give the key back when sending the notification failed. */
    internal fun release(reason: String) {
        shownReasons.remove(reason)
    }

    fun reset() {
        shownReasons.clear()
    }

    companion object {
        fun getInstance(project: Project): RtlumeLspNotificationState = project.service()
    }
}
