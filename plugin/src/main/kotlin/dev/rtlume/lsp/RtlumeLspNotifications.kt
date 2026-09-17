package dev.rtlume.lsp

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import dev.rtlume.settings.RtlumeSettingsConfigurable

/**
 * "Server can't be started" must never fail silently (PLAN.md §4 M2 spec 2).
 * The notification group itself is registered in plugin.xml.
 */
object RtlumeLspNotifications {

    private const val GROUP_ID = "RTLume LSP"

    private const val REASON_SERVER_NOT_FOUND = "server-not-found"
    private const val REASON_SHUTDOWN_UNEXPECTEDLY = "shutdown-unexpectedly"

    fun notifyServerNotFound(project: Project, configuredPath: String) {
        if (!RtlumeLspNotificationState.getInstance(project).shouldNotify(REASON_SERVER_NOT_FOUND)) return

        val content = if (configuredPath.isBlank()) {
            "RTLume couldn't find slang-server on PATH. Verilog/SystemVerilog language features (diagnostics, " +
                "go to definition, rename, ...) won't be available until it's configured."
        } else {
            "RTLume's configured slang-server path (\"$configuredPath\") doesn't exist or isn't executable. " +
                "Verilog/SystemVerilog language features won't be available until it's fixed."
        }
        notify(project, content)
    }

    fun notifyServerShutdownUnexpectedly(project: Project) {
        if (!RtlumeLspNotificationState.getInstance(project).shouldNotify(REASON_SHUTDOWN_UNEXPECTEDLY)) return

        notify(
            project,
            "slang-server stopped unexpectedly. Verilog/SystemVerilog language features won't be available " +
                "until it's restarted.",
        )
    }

    private fun notify(project: Project, content: String) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification(content, NotificationType.WARNING)
            .addAction(
                object : NotificationAction("Configure…") {
                    override fun actionPerformed(e: AnActionEvent, notification: Notification) {
                        ShowSettingsUtil.getInstance().showSettingsDialog(project, RtlumeSettingsConfigurable::class.java)
                    }
                },
            )
            .notify(project)
    }
}
