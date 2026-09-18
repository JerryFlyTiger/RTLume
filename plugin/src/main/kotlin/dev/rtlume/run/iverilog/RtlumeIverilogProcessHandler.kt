package dev.rtlume.run.iverilog

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.PtyCommandLine
import com.intellij.execution.process.KillableProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.util.Key
import com.intellij.util.io.BaseOutputReader
import java.io.OutputStream

/**
 * Runs [stages] one after another into a single [ProcessHandler]/console
 * (PLAN.md §4 M5b spec 3): the platform has no ready-made "chain of
 * processes" handler (PLAN.md §4 M5 開工前偵察 1), so this one drives each
 * [GeneralCommandLine] with its own [KillableProcessHandler], forwards its
 * output into this handler's own [notifyTextAvailable], and moves on to the
 * next stage only if the previous one exited 0. The whole run's exit code is
 * the last stage that actually ran.
 *
 * Stop/kill (platform calls [destroyProcessImpl]) is forwarded to whichever
 * stage is currently running - there is never more than one live child.
 *
 * [closeStdinForLastStage] closes the final stage's stdin right after it
 * starts: `vvp -N` otherwise blocks forever on a bare `$stop` waiting for
 * interactive input (PLAN.md §4 M5 開工前偵察 2 - "`$stop` 沒加 `-n`/`-N` 時
 * vvp 進互動模式等 stdin"). Skipped for a [PtyCommandLine] stage: a PTY's
 * parent-side input and output share one underlying fd pair, so closing
 * "just stdin" there closes the master and breaks the child's stdout too
 * (observed as `fflush: Input/output error` from the child) - `-N` alone
 * already prevents the hang this exists for (PLAN.md §4 M5b 第 1 輪冷讀
 * item 2's 不修 note: "「關閉 stdin」沒有測試守：`-N` 單獨就能防止卡住").
 */
class RtlumeIverilogProcessHandler(
    private val stages: List<GeneralCommandLine>,
    private val closeStdinForLastStage: Boolean,
    /**
     * Printed to the console before any stage runs (PLAN.md §4 M5b spec 3:
     * "filelist diagnostics 印到 console"). If [stages] is empty this is the
     * only output the run produces, and it terminates with exit code 1
     * without starting iverilog (spec 3: "缺檔或循環這類錯誤就停止，不啟動
     * iverilog").
     */
    private val preambleText: String? = null,
    /**
     * Builds the [KillableProcessHandler] for one stage; overridable only by
     * tests, to deterministically reproduce the handoff race fixed below
     * (M5b 第 1 輪冷讀 item 1) by triggering a concurrent [destroyProcess]
     * from inside the factory, i.e. exactly between the real OS process
     * being spawned ([KillableProcessHandler]'s constructor starts it,
     * `OSProcessHandler.java:44`) and [runStage] deciding whether a destroy
     * arrived first.
     *
     * The default builds each stage as a [com.intellij.execution.configurations.PtyCommandLine]-backed
     * handler (PLAN.md §4 M5b 第 1 輪冷讀 item 2): iverilog/vvp fully buffer
     * stdout when it isn't a TTY, so nothing reaches this handler's console
     * until the child's libc buffer fills or the process exits - which never
     * happens for a `forever` loop that only occasionally prints. Giving the
     * child a real PTY switches its libc to line-buffered, matching
     * `plugins/sh`'s `ShRunConfigurationProfileState#createProcessHandler`.
     * [stages] themselves are expected to already be [com.intellij.execution.configurations.PtyCommandLine]s
     * (built by the caller) - only [BaseOutputReader.Options] needs
     * overriding here, on the handler side.
     */
    private val handlerFactory: (GeneralCommandLine) -> KillableProcessHandler = { commandLine ->
        object : KillableProcessHandler(commandLine) {
            override fun readerOptions(): BaseOutputReader.Options = BaseOutputReader.Options.forTerminalPtyProcess()
        }
    },
) : ProcessHandler() {

    private val currentLock = Any()
    private var current: KillableProcessHandler? = null
    private var destroyRequested = false

    override fun startNotify() {
        super.startNotify()
        if (preambleText != null) notifyTextAvailable(preambleText, ProcessOutputTypes.STDERR)
        if (stages.isEmpty()) {
            notifyProcessTerminated(1)
            return
        }
        runStage(0)
    }

    private fun runStage(index: Int) {
        val commandLine = stages[index]
        val handler = try {
            handlerFactory(commandLine)
        } catch (e: Exception) {
            notifyTextAvailable("Couldn't start \"${commandLine.exePath}\": ${e.message}\n", ProcessOutputTypes.SYSTEM)
            notifyProcessTerminated(1)
            return
        }

        val alreadyDestroying = synchronized(currentLock) {
            if (destroyRequested) {
                true
            } else {
                current = handler
                false
            }
        }
        if (alreadyDestroying) {
            // The real OS process is already running (started by the
            // KillableProcessHandler constructor above, before this
            // handler had a chance to become `current`) - a concurrent
            // destroyProcess() that landed in the gap between that
            // construction and the synchronized check above would
            // otherwise leak it. Kill it directly; it never needs
            // startNotify() to have been called (KillableProcessHandler.
            // killProcess() operates on the raw Process, not handler state).
            handler.killProcess()
            notifyProcessTerminated(1)
            return
        }

        handler.addProcessListener(
            object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    notifyTextAvailable(event.text, outputType)
                }

                override fun processTerminated(event: ProcessEvent) {
                    val destroying = synchronized(currentLock) {
                        current = null
                        destroyRequested
                    }
                    val isLastStage = index == stages.size - 1
                    if (event.exitCode == 0 && !isLastStage && !destroying) {
                        runStage(index + 1)
                    } else {
                        notifyProcessTerminated(event.exitCode)
                    }
                }
            },
        )
        handler.startNotify()
        if (closeStdinForLastStage && index == stages.size - 1 && commandLine !is PtyCommandLine) {
            handler.processInput.close()
        }
    }

    override fun destroyProcessImpl() {
        val child = synchronized(currentLock) {
            destroyRequested = true
            current
        }
        if (child == null) {
            // Between stages, or before the first one has started: nothing to
            // kill right now, the next runStage() call will see destroyRequested.
            if (isStartNotified) notifyProcessTerminated(1)
        } else {
            child.killProcess()
        }
    }

    override fun detachProcessImpl() = destroyProcessImpl()

    override fun detachIsDefault(): Boolean = false

    override fun getProcessInput(): OutputStream? = synchronized(currentLock) { current?.processInput }
}
