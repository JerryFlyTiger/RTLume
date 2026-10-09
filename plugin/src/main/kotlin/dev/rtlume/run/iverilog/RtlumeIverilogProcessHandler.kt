package dev.rtlume.run.iverilog

import com.intellij.execution.configurations.GeneralCommandLine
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
 * stdin is deliberately never closed: the user can type into the console
 * for a testbench that reads stdin. `$stop` is handled by vvp `-N`
 * (`testStopKeywordExitsWithoutHanging` guards it).
 */
class RtlumeIverilogProcessHandler(
    private val stages: List<GeneralCommandLine>,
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
     * The default builds each stage as a plain pipe-backed handler (PLAN.md
     * §4 M14): vvp is run with `-i` so its stdout is unbuffered, and a PTY
     * is avoided because pty4j can report a false EOF and lose trailing
     * output. The reader is pinned to [BaseOutputReader.Options.BLOCKING]
     * (the non-blocking one can drop data). Not
     * [BaseOutputReader.Options.forMostlySilentProcess]: it returns BLOCKING
     * when the system property
     * `output.reader.blocking.mode.for.mostly.silent.processes` (default
     * true) is true, or when `output.reader.blocking.mode` is true, and
     * NON_BLOCKING only when both are false.
     */
    private val handlerFactory: (GeneralCommandLine) -> KillableProcessHandler = { commandLine ->
        object : KillableProcessHandler(commandLine) {
            override fun readerOptions(): BaseOutputReader.Options = BaseOutputReader.Options.BLOCKING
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
