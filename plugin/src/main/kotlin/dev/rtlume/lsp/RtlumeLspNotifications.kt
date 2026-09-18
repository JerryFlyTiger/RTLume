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
 *
 * Both public functions here can run on a background thread after the
 * project has already been disposed (e.g. the project closes while a client
 * is still starting up - see [RtlumeLspClientDescriptor.lspServerListener]'s
 * KDoc), so both guard on [Project.isDisposed] first.
 *
 * The guard is load-bearing only in [notifyServerNotFound]: `project.service()`
 * (used by [RtlumeLspNotificationState.getInstance]) throws
 * `AlreadyDisposedException` on a disposed container, uncaught
 * (`ComponentManagerImpl.doGetService`). [notifyServerShutdownUnexpectedly]
 * touches no project service, and the platform's own `Notifications.Bus.notify`
 * already no-ops for a disposed project (`Notifications.java:63-77`), so its
 * guard is redundant belt-and-braces - kept so both entry points follow the
 * same rule, and deliberately not covered by a test that cannot observe it
 * (PLAN.md records the surviving mutation).
 */
object RtlumeLspNotifications {

    private const val GROUP_ID = "RTLume LSP"

    private const val REASON_SERVER_NOT_FOUND = "server-not-found"

    fun notifyServerNotFound(project: Project, configuredPath: String) {
        if (project.isDisposed) return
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

    /**
     * Dedup is the caller's job, not this function's: [RtlumeLspClientDescriptor.lspServerListener]
     * only calls this once per descriptor instance (PLAN.md §4 M2), so a
     * project-wide reason here would either swallow a second, unrelated
     * client's crash or need resetting on every restart - see that class's
     * KDoc.
     */
    fun notifyServerShutdownUnexpectedly(project: Project) {
        if (project.isDisposed) return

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
