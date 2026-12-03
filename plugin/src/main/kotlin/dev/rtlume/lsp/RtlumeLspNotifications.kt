package dev.rtlume.lsp

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.lsp.api.LspClientManager
import dev.rtlume.project.RtlumeProjectSettingsConfigurable
import dev.rtlume.settings.RtlumeSettingsConfigurable

/**
 * "Server can't be started" must never fail silently (PLAN.md §4 M2 spec 2).
 * The notification group itself is registered in plugin.xml.
 *
 * Every public function here can run on a background thread after the
 * project has already been disposed (e.g. the project closes while a client
 * is still starting up - see [RtlumeLspClientDescriptor.lspServerListener]'s
 * KDoc), so each guards on [Project.isDisposed] first.
 *
 * The guard is load-bearing in every function that dedups through
 * [RtlumeLspNotificationState.getInstance] ([notifyServerNotFound],
 * [notifyDarkfieldNotFound], and every other function that dedups through
 * `notifyOnce`):
 * `project.service()` throws `AlreadyDisposedException` on a disposed
 * container, uncaught (`ComponentManagerImpl.doGetService`).
 * [notifyServerShutdownUnexpectedly] touches no project service, and the
 * platform's own `Notifications.Bus.notify` already no-ops for a disposed
 * project (`Notifications.java:63-77`), so its guard is redundant
 * belt-and-braces - kept so all entry points follow the same rule, and
 * deliberately not covered by a test that cannot observe it (PLAN.md records
 * the surviving mutation).
 *
 * The dedup key is released again when sending fails (see `notifyOnce`,
 * PLAN.md M27), so a cancelled attempt doesn't silence the reason for good.
 */
object RtlumeLspNotifications {

    /** Also used as [dev.rtlume.format.RtlumeFormattingService]'s `getNotificationGroupId()` (PLAN.md §4 M3b spec 3). */
    const val GROUP_ID = "RTLume LSP"

    /** The `serverName` [RtlumeLspClientDescriptor] passes when launched through darkfield-lsp. */
    const val DARKFIELD_SERVER_NAME = "darkfield-lsp"

    private const val REASON_SERVER_NOT_FOUND = "server-not-found"
    private const val REASON_DARKFIELD_NOT_FOUND = "darkfield-not-found"
    private const val REASON_COMPILATION_SOURCE_MISSING_PREFIX = "compilation-source-missing:"
    private const val REASON_PERSONAL_DEFINES_WRITE_FAILED = "personal-defines-write-failed"
    private const val REASON_FORMAT_EXECUTABLE_NOT_FOUND = "format-executable-not-found"
    private const val REASON_LINT_EXECUTABLE_NOT_FOUND = "lint-executable-not-found"
    private const val REASON_VERILATOR_NOT_FOUND = "verilator-not-found"
    private const val REASON_VERILATOR_NEEDS_BUILD_FILE = "verilator-needs-build-file"
    private const val REASON_VERILATOR_LINT_FAILED = "verilator-lint-failed"
    private const val REASON_WAVEFORM_VIEWER_UNAVAILABLE = "waveform-viewer-unavailable"
    private const val REASON_NO_RUNNING_CLIENT_FOR_WAVEFORM = "no-running-client-for-waveform"
    private const val REASON_EMBEDDED_VIEWER_UNSUPPORTED = "embedded-viewer-unsupported"

    fun notifyServerNotFound(project: Project, configuredPath: String) {
        if (project.isDisposed) return
        notifyOnce(project, REASON_SERVER_NOT_FOUND) {
            val content = if (configuredPath.isBlank()) {
                "RTLume couldn't find slang-server bundled with the plugin or on PATH. Verilog/SystemVerilog language features (diagnostics, " +
                    "go to definition, rename, ...) won't be available until it's configured."
            } else {
                "RTLume's configured slang-server path (\"$configuredPath\") doesn't exist or isn't executable. " +
                    "Verilog/SystemVerilog language features won't be available until it's fixed."
            }
            notify(project, content)
        }
    }

    /**
     * Darkfield is opt-in (PLAN.md M12 D13), so a bad value is never papered
     * over by falling back to slang-server: the LSP doesn't start at all.
     * Own reason key so it neither shares nor swallows [notifyServerNotFound].
     */
    fun notifyDarkfieldNotFound(project: Project, field: RtlumeDarkfieldPathResolver.Field, configuredValue: String) {
        if (project.isDisposed) return
        notifyOnce(project, REASON_DARKFIELD_NOT_FOUND) {
            val content = when (field) {
                RtlumeDarkfieldPathResolver.Field.DARKFIELD_LSP ->
                    "RTLume's configured darkfield-lsp path (\"$configuredValue\") doesn't exist or isn't executable. " +
                        "The language server was not started; clear the setting to use slang-server directly."
                RtlumeDarkfieldPathResolver.Field.UVM_SRC ->
                    "RTLume's configured Darkfield UVM source directory (\"$configuredValue\") doesn't exist or isn't a directory. " +
                        "The language server was not started; clear the setting to start darkfield-lsp without --uvm-src."
            }
            notify(project, content)
        }
    }

    /**
     * Dedup is the caller's job, not this function's: [RtlumeLspClientDescriptor.lspServerListener]
     * only calls this once per descriptor instance (PLAN.md §4 M2), so a
     * project-wide reason here would either swallow a second, unrelated
     * client's crash or need resetting on every restart - see that class's
     * KDoc.
     */
    fun notifyServerShutdownUnexpectedly(project: Project, serverName: String) {
        if (project.isDisposed) return

        val darkfieldHint = if (serverName == DARKFIELD_SERVER_NAME) {
            " darkfield-lsp also exits immediately when it can't start slang-server, so check the slang-server path too."
        } else {
            ""
        }
        notify(
            project,
            "$serverName stopped unexpectedly. Verilog/SystemVerilog language features won't be available " +
                "until it's restarted.$darkfieldHint",
        )
    }

    /**
     * PLAN.md §4 M3a spec 2: a configured build/top file that doesn't exist
     * on disk is otherwise a silent no-op (slang-server reports it only via
     * `window/showMessage`, which the built-in LSP API doesn't expose a hook
     * for - PLAN.md §4 M2 開工前偵察). Dedup is per *path*, not just per
     * project, matching spec 2's "同一路徑只跳一次" - a project alternating
     * between two bad paths must notify about each.
     */
    fun notifyCompilationSourceFileMissing(project: Project, path: String) {
        if (project.isDisposed) return
        notifyOnce(project, REASON_COMPILATION_SOURCE_MISSING_PREFIX + path) {
            notifyWithProjectSettings(
                project,
                "RTLume's configured build/top file (\"$path\") doesn't exist. The compilation source won't take " +
                    "effect until it's fixed.",
            )
        }
    }

    /** PLAN.md §4 M3a spec 3: "JSON 解析失敗就不寫，跳錯誤通知". */
    fun notifyPersonalDefinesWriteFailed(project: Project, reason: String) {
        if (project.isDisposed) return
        notifyOnce(project, REASON_PERSONAL_DEFINES_WRITE_FAILED) {
            notify(
                project,
                "RTLume couldn't update .slang/local/server.json: $reason. Personal defines were not written.",
            )
        }
    }

    /**
     * PLAN.md §4 M3b spec 3: "找不到執行檔 → onError，並跳通知附「Configure…」
     * （開 application 設定頁）". Dedup mirrors [notifyServerNotFound]: reset
     * by [dev.rtlume.settings.RtlumeSettingsConfigurable.apply], which already
     * resets every reason for the project on every application-settings Apply.
     */
    fun notifyFormatExecutableNotFound(project: Project, configuredPath: String) {
        if (project.isDisposed) return
        notifyOnce(project, REASON_FORMAT_EXECUTABLE_NOT_FOUND) {
            val content = if (configuredPath.isBlank()) {
                "RTLume couldn't find verible-verilog-format bundled with the plugin or on PATH. Reformat Code won't work until it's configured."
            } else {
                "RTLume's configured verible-verilog-format path (\"$configuredPath\") doesn't exist or isn't executable. " +
                    "Reformat Code won't work until it's fixed."
            }
            notify(project, content)
        }
    }

    /**
     * PLAN.md §4 M3c spec 2: "找不到執行檔：跳一次通知（附「Configure…」），之後
     * 不再跳，直到設定變更". Dedup mirrors [notifyFormatExecutableNotFound]:
     * reset by [dev.rtlume.settings.RtlumeSettingsConfigurable.apply] (app
     * settings) and [dev.rtlume.project.RtlumeProjectSettingsConfigurable.apply]
     * (project settings), both of which already reset every reason on Apply.
     */
    fun notifyLintExecutableNotFound(project: Project, configuredPath: String) {
        if (project.isDisposed) return
        notifyOnce(project, REASON_LINT_EXECUTABLE_NOT_FOUND) {
            val content = if (configuredPath.isBlank()) {
                "RTLume couldn't find verible-verilog-lint bundled with the plugin or on PATH. Lint warnings won't be available until it's configured."
            } else {
                "RTLume's configured verible-verilog-lint path (\"$configuredPath\") doesn't exist or isn't executable. " +
                    "Lint warnings won't be available until it's fixed."
            }
            notify(project, content)
        }
    }

    /**
     * PLAN.md §4 M11 D1: verilator lint is enabled but the executable can't be
     * run. Dedup mirrors [notifyLintExecutableNotFound] (reset on Apply).
     */
    fun notifyVerilatorNotFound(project: Project, configuredPath: String) {
        if (project.isDisposed) return
        notifyOnce(project, REASON_VERILATOR_NOT_FOUND) {
            val content = if (configuredPath.isBlank()) {
                "RTLume couldn't find verilator on PATH. Verilator lint warnings won't be available until it's configured."
            } else {
                "RTLume's configured verilator path (\"$configuredPath\") doesn't exist or isn't executable. " +
                    "Verilator lint warnings won't be available until it's fixed."
            }
            notify(project, content)
        }
    }

    /** PLAN.md §4 M11 D2: lint enabled outside build-file mode; offers the project settings page. */
    fun notifyVerilatorNeedsBuildFile(project: Project) {
        if (project.isDisposed) return
        notifyOnce(project, REASON_VERILATOR_NEEDS_BUILD_FILE) {
            NotificationGroupManager.getInstance()
                .getNotificationGroup(GROUP_ID)
                .createNotification(
                    "Verilator lint needs a build file (.f). In RTLume project settings, set the compilation source to a build file and choose the .f file.",
                    NotificationType.WARNING,
                )
                .addAction(
                    object : NotificationAction("Open project settings") {
                        override fun actionPerformed(e: AnActionEvent, notification: Notification) {
                            if (project.isDisposed) return
                            ShowSettingsUtil.getInstance().showSettingsDialog(project, RtlumeProjectSettingsConfigurable::class.java)
                        }
                    },
                )
                .notify(project)
        }
    }

    /**
     * PLAN.md §4 M11 D4: verilator exited non-zero without any located
     * `%Error`, i.e. a configuration problem. [text] is verilator's
     * own output, so it is HTML-escaped (notification content is HTML).
     * Offers the project settings page, like [notifyVerilatorNeedsBuildFile].
     *
     * @param text the parser's first `%Error` text (without the `%Error: `
     *   prefix), or `failed to start verilator: …`, or
     *   `verilator exited with code N`.
     */
    fun notifyVerilatorLintFailed(project: Project, text: String) {
        if (project.isDisposed) return
        notifyOnce(project, REASON_VERILATOR_LINT_FAILED) {
            NotificationGroupManager.getInstance()
                .getNotificationGroup(GROUP_ID)
                .createNotification(
                    "Verilator lint failed: ${StringUtil.escapeXmlEntities(text)}",
                    NotificationType.WARNING,
                )
                .addAction(
                    object : NotificationAction("Open project settings") {
                        override fun actionPerformed(e: AnActionEvent, notification: Notification) {
                            if (project.isDisposed) return
                            ShowSettingsUtil.getInstance().showSettingsDialog(project, RtlumeProjectSettingsConfigurable::class.java)
                        }
                    },
                )
                .notify(project)
        }
    }

    /**
     * PLAN.md §4 M5c spec 3: sending `slang.openWaveform` when the viewer
     * from the effective `wcpCommand` can't be resolved hangs slang-server
     * (M5 開工前偵察), so [dev.rtlume.run.waveform.RtlumeWaveformOpener] falls
     * back to an external/default program instead and, once, explains why.
     * Dedup mirrors [notifyFormatExecutableNotFound]: reset by
     * [dev.rtlume.settings.RtlumeSettingsConfigurable.apply], which already
     * resets every reason for the project on every application-settings
     * Apply (covers the case where the fix is setting
     * `externalWaveformViewerPath`).
     *
     * @param unreadableConfigFile PLAN.md §4 M5c 第 1 輪冷讀 item 2: when the
     *   viewer is unavailable because a config layer exists but didn't parse
     *   (see [dev.rtlume.run.waveform.RtlumeWcpCommandResolver.Resolution]),
     *   which layer that was - `null` for the ordinary "resolved viewer just
     *   isn't runnable" case.
     */
    fun notifyWaveformViewerUnavailable(project: Project, unreadableConfigFile: String? = null) {
        if (project.isDisposed) return
        notifyOnce(project, REASON_WAVEFORM_VIEWER_UNAVAILABLE) {
            val content = if (unreadableConfigFile != null) {
                "RTLume couldn't read \"$unreadableConfigFile\", so it doesn't know the effective wcpCommand and won't " +
                    "guess. Opening the waveform file with an external viewer or the system default program instead."
            } else {
                "RTLume couldn't start a WCP waveform viewer (e.g. Surfer). Opening the waveform file with " +
                    "an external viewer or the system default program instead."
            }
            notify(project, content)
        }
    }

    /**
     * PLAN.md §4 M5c 第 1 輪冷讀 item 5: separate from
     * [notifyWaveformViewerUnavailable] - "no running LSP client to ask" and
     * "the viewer itself can't start" are different problems with different
     * fixes, and sharing one message misrepresented the first as the second.
     * Dedup mirrors [notifyWaveformViewerUnavailable].
     */
    fun notifyNoRunningLspClientForWaveform(project: Project) {
        if (project.isDisposed) return
        notifyOnce(project, REASON_NO_RUNNING_CLIENT_FOR_WAVEFORM) {
            notify(
                project,
                "RTLume has no running slang-server connection for this project, so it can't ask it to open the " +
                    "waveform viewer. Opening the waveform file with the configured external viewer, Surfer, or the system default program " +
                    "instead.",
            )
        }
    }

    /**
     * PLAN.md §4 M5c 第 1 輪冷讀 item 6: `slang.openWaveform` timing out used
     * to only write to the IDE log
     * ([com.intellij.platform.lsp.api.LspClient.sendRequestSync]'s own
     * internal `logInfo`, never surfaced to the user). A stuck slang-server
     * also stops answering every *other* request (M5 開工前偵察: single
     * worker thread), so this offers a restart - not an automatic one, since
     * restarting is disruptive and the user may be mid-edit.
     */
    fun notifySlangServerMaybeStuck(project: Project) {
        if (project.isDisposed) return

        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification(
                "slang-server didn't respond to a waveform-viewer request in time; it may be stuck.",
                NotificationType.WARNING,
            )
            .addAction(
                object : NotificationAction("Restart slang-server") {
                    override fun actionPerformed(e: AnActionEvent, notification: Notification) {
                        restartSlangServerIfNotDisposed(project)
                    }
                },
            )
            .notify(project)
    }

    /**
     * M32 C2: the embedded waveform viewer's WCP link to slang-server broke, so the opener fell back to an external
     * viewer. Not deduplicated (same as [notifySlangServerMaybeStuck]): after the user restarts, the next failure
     * must be visible again. The action only restarts when the user clicks it.
     */
    fun notifyEmbeddedWcpLinkLost(project: Project) {
        if (project.isDisposed) return
        notifyWithRestartAction(
            project,
            "The embedded waveform viewer lost its connection to slang-server, so the file was handed to an external " +
                "program instead. " +
                "Restart slang-server to use the embedded viewer again.",
        )
    }

    /**
     * M33 S2a: the waveform viewer's WCP link to slang-server is dead, so the file was handed to an external program
     * instead of WCP.
     * Not deduplicated, see [notifyEmbeddedWcpLinkLost].
     */
    fun notifyWaveformViewerLinkLost(project: Project) {
        if (project.isDisposed) return
        notifyWithRestartAction(
            project,
            "The waveform viewer lost its WCP connection to slang-server, so the file was handed to an external program instead of WCP. " +
                "Features such as jumping from the waveform to source are unavailable for now. " +
                "Restart slang-server to restore them.",
        )
    }

    /**
     * M33 S2a: the waveform viewer has not connected to slang-server yet, so the file was handed to an external
     * program instead of WCP.
     * Not deduplicated, see [notifyEmbeddedWcpLinkLost].
     */
    fun notifyWaveformViewerNotConnected(project: Project) {
        if (project.isDisposed) return
        notifyWithRestartAction(
            project,
            "The waveform viewer hasn't connected to slang-server yet (it may still be starting), so the file was " +
                "handed to an external program instead of WCP. If this keeps happening, restart slang-server.",
        )
    }

    /**
     * M33 S2b1: sending `slang.openWaveform` to slang-server threw, so the file was handed to an external program.
     * The request may have reached slang-server, so the sentinel stays AWAITING and later opens are held back.
     * Not deduplicated, see [notifyEmbeddedWcpLinkLost].
     */
    fun notifyWaveformRequestFailed(project: Project) {
        if (project.isDisposed) return
        notifyWithRestartAction(
            project,
            "Couldn't send the waveform request to slang-server, so the file was handed to an external program " +
                "instead. If waveform features stay unavailable, restart slang-server.",
        )
    }

    /** M32 C2: the embedded viewer could not be used with the running slang-server. Not deduplicated, see [notifyEmbeddedWcpLinkLost]. */
    fun notifyEmbeddedViewerFailedToStart(project: Project) {
        if (project.isDisposed) return
        notifyWithRestartAction(
            project,
            "The embedded waveform viewer couldn't be used with the running slang-server, so the file was handed to " +
                "an external program instead. Restart slang-server to try again.",
        )
    }

    /**
     * M32 D1a: slang asked to show the embedded viewer, but no viewer page reported ready within the timeout.
     * Not deduplicated, see [notifyEmbeddedWcpLinkLost].
     */
    fun notifyEmbeddedViewerNotReady(project: Project) {
        if (project.isDisposed) return
        notifyWithRestartAction(
            project,
            "The embedded waveform viewer didn't finish loading within 30 seconds. Check the RTLume Waveform " +
                "tool window, or restart slang-server to try again.",
        )
    }

    /** M32 C2: this IDE runtime has no JCEF. Once per project. */
    fun notifyEmbeddedViewerUnsupported(project: Project) {
        if (project.isDisposed) return
        notifyOnce(project, REASON_EMBEDDED_VIEWER_UNSUPPORTED) {
            notify(
                project,
                "The embedded waveform viewer needs JCEF, which this IDE runtime doesn't support. RTLume uses the " +
                    "external waveform viewer instead.",
            )
        }
    }

    private fun notifyWithRestartAction(project: Project, content: String) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification(content, NotificationType.WARNING)
            .addAction(
                object : NotificationAction("Restart slang-server") {
                    override fun actionPerformed(e: AnActionEvent, notification: Notification) {
                        restartSlangServerIfNotDisposed(project)
                    }
                },
            )
            .notify(project)
    }

    /**
     * PLAN.md §4 M5c 第 2 輪冷讀 item 4: the notification created by
     * [notifySlangServerMaybeStuck] can linger in the IDE long after the
     * project that created it closes, and this action's `project` is
     * captured once at notify-time (there's no per-click event to read a
     * fresh one from) - so the click itself, not just the notify call, needs
     * its own [Project.isDisposed] guard. Split out (like [timedOut]) so the
     * guard is testable without a real click event.
     */
    internal fun restartSlangServerIfNotDisposed(project: Project) {
        if (project.isDisposed) return
        LspClientManager.getInstance(project).stopAndRestartClientsIfNeeded(RtlumeLspIntegrationProvider::class.java)
    }

    /**
     * PLAN.md §4 M6 spec 4: "Set as Active Instance" right-click action -
     * `slang.setActiveInstance` returning `false` (path unresolvable, e.g.
     * the instance vanished after a recompile) must not fail silently.
     */
    fun notifySetActiveInstanceFailed(project: Project, hierPath: String) {
        if (project.isDisposed) return

        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification("slang-server couldn't set \"$hierPath\" as the active instance.", NotificationType.WARNING)
            .notify(project)
    }

    /** PLAN.md M17 D1: `slang.showInHierarchy` named an instance the built hierarchy tree does not contain. */
    fun notifyHierarchyInstanceNotFound(project: Project, hierPath: String) {
        if (project.isDisposed) return

        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification(
                "Could not find instance ${StringUtil.escapeXmlEntities(hierPath)} in the hierarchy",
                NotificationType.WARNING,
            )
            .notify(project)
    }

    /**
     * PLAN.md §4 M18 G5: Generate Build File refuses in an untrusted project, since bender and fusesoc
     * can execute code from it. No dedup: every press of the action should show its result.
     *
     * @param tool display name, `Bender` or `FuseSoC`.
     */
    fun notifyGenerateBuildFileUntrusted(project: Project, tool: String) {
        if (project.isDisposed) return

        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification(
                "RTLume runs $tool only in trusted projects: it can execute code from the project " +
                    "(generators, dependency fetches). Trust the project, then run Generate Build File again.",
                NotificationType.WARNING,
            )
            .notify(project)
    }

    /**
     * PLAN.md §4 M18: the bender / fusesoc executable could not be resolved. No dedup. Offers the
     * application settings page where the path lives.
     *
     * @param tool display name, `Bender` or `FuseSoC`.
     */
    fun notifyGenerateToolNotFound(project: Project, tool: String, configuredPath: String) {
        if (project.isDisposed) return

        val content = if (configuredPath.isBlank()) {
            "$tool not found on PATH."
        } else {
            "$tool not found at \"${StringUtil.escapeXmlEntities(configuredPath)}\"."
        }
        notify(project, content)
    }

    /**
     * PLAN.md §4 M18: the tool failed or its output could not be turned into a build file. No dedup.
     * [message] and [stderrTail] are external text, so they are HTML-escaped (notification content is HTML).
     */
    fun notifyGenerateBuildFileFailed(project: Project, message: String, stderrTail: List<String>) {
        if (project.isDisposed) return

        val stderr = if (stderrTail.isEmpty()) "" else "<br>" + stderrTail.joinToString("<br>") { StringUtil.escapeXmlEntities(it) }
        notifyWithProjectSettings(project, "Generate Build File failed: ${StringUtil.escapeXmlEntities(message)}$stderr")
    }

    /** Longest line (in chars, before escaping) that [escapeNotificationLines] keeps. */
    internal const val MAX_NOTIFICATION_LINE = 500

    /**
     * External text for notification HTML: each line is cut to [MAX_NOTIFICATION_LINE] chars first and escaped
     * after, so the cut can never split an entity such as `&lt;`. A cut line ends with an ellipsis. Lines are
     * joined with `<br>`.
     */
    internal fun escapeNotificationLines(text: String): String =
        text.lines().joinToString("<br>") { line ->
            if (line.length <= MAX_NOTIFICATION_LINE) {
                StringUtil.escapeXmlEntities(line)
            } else {
                var end = MAX_NOTIFICATION_LINE
                // Do not split a surrogate pair.
                if (Character.isHighSurrogate(line[end - 1])) end--
                StringUtil.escapeXmlEntities(line.substring(0, end)) + "…"
            }
        }

    /** PLAN.md M23 E: Show Schematic / Show State Machines in an untrusted project. No dedup. */
    fun notifySchematicUntrusted(project: Project) {
        if (project.isDisposed) return

        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification(
                "RTLume runs yosys only in trusted projects: it reads the project's source files. " +
                    "Trust the project, then show the diagram again.",
                NotificationType.WARNING,
            )
            .notify(project)
    }

    /**
     * PLAN.md M23 E (D5): diagrams are built from the build file only. Shown for every other compilation source, a
     * blank, missing or unreadable build file, and a build file that lists no source file. No dedup. Opens the
     * project settings page.
     */
    fun notifySchematicNeedsBuildFile(project: Project) {
        if (project.isDisposed) return

        notifyWithProjectSettings(
            project,
            "Show Schematic and Show State Machines need a build file that exists, parses and lists at least " +
                "one source file. Open the project settings, change the source to build file and pick one.",
        )
    }

    /**
     * PLAN.md M23 E: the diagram pipeline failed. [message] and every [stderrTail] line are external text: cut to
     * [MAX_NOTIFICATION_LINE] chars, then HTML-escaped. Opens the application settings page, where the yosys and
     * dot paths live. No dedup.
     */
    fun notifySchematicFailed(project: Project, message: String, stderrTail: List<String>) {
        if (project.isDisposed) return

        val stderr = if (stderrTail.isEmpty()) "" else "<br>" + stderrTail.joinToString("<br>") { escapeNotificationLines(it) }
        notify(project, "Diagram failed: ${escapeNotificationLines(message)}$stderr")
    }

    /** PLAN.md M23 E: the schematic has more cells than the drawing limit. No dedup. */
    fun notifySchematicTooLarge(project: Project, top: String, cellCount: Int) {
        if (project.isDisposed) return

        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification(
                "The schematic of ${escapeNotificationLines(top)} has $cellCount cells, which is too large to draw. " +
                    "Pick a module lower in the hierarchy.",
                NotificationType.WARNING,
            )
            .notify(project)
    }

    /**
     * PLAN.md M23 E: no `$fsm` cell after `fsm_extract`. INFORMATION, not WARNING: nothing is wrong, yosys just
     * does not recognise every state machine. No dedup.
     */
    fun notifySchematicNoFsm(project: Project, top: String) {
        if (project.isDisposed) return

        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification(
                "yosys found no state machine in ${escapeNotificationLines(top)}. It does not detect a state register " +
                    "that is connected to a port, a self-resetting state machine, or one whose branches each " +
                    "have their own synchronous reset.",
                NotificationType.INFORMATION,
            )
            .notify(project)
    }

    /**
     * Dedups on [reason], and releases the key again if [show] throws
     * (PLAN.md M27): `shouldNotify` already recorded it, so a failure after
     * that (typically a `ProcessCanceledException`) would otherwise silence
     * this reason for good. The exception is rethrown unchanged so the
     * platform can restart the read action. The key is deliberately claimed
     * *before* [show], not after: claiming after lets two threads both show.
     */
    private inline fun notifyOnce(project: Project, reason: String, show: () -> Unit) {
        val state = RtlumeLspNotificationState.getInstance(project)
        if (!state.shouldNotify(reason)) return
        try {
            show()
        } catch (t: Throwable) {
            state.release(reason)
            throw t
        }
    }

    /** Like [notify] but the action opens the project settings page (PLAN.md §4 M18 G9). */
    private fun notifyWithProjectSettings(project: Project, content: String) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification(content, NotificationType.WARNING)
            .addAction(
                object : NotificationAction("Open project settings") {
                    override fun actionPerformed(e: AnActionEvent, notification: Notification) {
                        if (project.isDisposed) return
                        ShowSettingsUtil.getInstance().showSettingsDialog(project, RtlumeProjectSettingsConfigurable::class.java)
                    }
                },
            )
            .notify(project)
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
