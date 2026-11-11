package dev.rtlume.exec

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.util.io.BaseDataReader
import dev.rtlume.RtlumePlatformTestCase
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread

/**
 * PLAN.md M9-2: [RtlumeStdinProcessRunner]'s timeout is wall-clock time, with
 * and without a progress indicator. Only POSIX `cat` / `sleep` are used so this
 * runs on the Linux CI too. Extends [RtlumePlatformTestCase] because
 * [ProgressManager.runProcess] needs an Application.
 */
class RtlumeStdinProcessRunnerTest : RtlumePlatformTestCase() {

    private fun sleepCommand() = GeneralCommandLine("sleep", "30").withCharset(StandardCharsets.UTF_8)

    private fun timed(block: () -> ProcessOutput): Pair<ProcessOutput, Long> {
        val start = System.nanoTime()
        val out = block()
        return out to (System.nanoTime() - start) / 1_000_000
    }

    fun testEchoesMultilineNonAsciiStdin() {
        val input = "module 測試;\nendmodule // ünïcödé ✓\n" + "line\n".repeat(20_000)
        val out = RtlumeStdinProcessRunner.run(
            GeneralCommandLine("cat").withCharset(StandardCharsets.UTF_8), input, 10_000)
        assertFalse(out.isTimeout)
        assertFalse(out.isCancelled)
        assertEquals(0, out.exitCode)
        assertEquals(input, out.stdout)
    }

    /** PLAN.md §4 M11 D7: `null` stdin is closed, so a process that reads to EOF still ends. */
    fun testNullStdinIsClosedSoReaderTerminates() {
        val out = RtlumeStdinProcessRunner.run(
            GeneralCommandLine("/bin/sh", "-c", "cat >/dev/null; echo ok").withCharset(StandardCharsets.UTF_8), null, 10_000)
        assertFalse(out.isTimeout)
        assertFalse(out.isCancelled)
        assertEquals(0, out.exitCode)
        assertEquals("ok", out.stdout.trim())
    }

    fun testTimeoutWithoutIndicatorIsWallClock() {
        val (out, ms) = timed { RtlumeStdinProcessRunner.run(sleepCommand(), "", 500) }
        assertTrue(out.isTimeout)
        assertFalse(out.isCancelled)
        assertKilled(out)
        assertTrue("took ${ms}ms", ms in 500..2000)
    }

    fun testTimeoutWithIndicatorIsWallClock() {
        var result: Pair<ProcessOutput, Long>? = null
        ProgressManager.getInstance().runProcess({
            result = timed { RtlumeStdinProcessRunner.run(sleepCommand(), "", 500) }
        }, EmptyProgressIndicator())
        val (out, ms) = result!!
        assertTrue(out.isTimeout)
        assertFalse(out.isCancelled)
        assertKilled(out)
        assertTrue("took ${ms}ms", ms in 500..2000)
    }

    fun testIndicatorCancelKillsProcess() {
        val indicator = EmptyProgressIndicator()
        var result: Pair<ProcessOutput, Long>? = null
        val canceller = thread(isDaemon = true) {
            Thread.sleep(300)
            indicator.cancel()
        }
        ProgressManager.getInstance().runProcess({
            result = timed { RtlumeStdinProcessRunner.run(sleepCommand(), "", 20_000) }
        }, indicator)
        canceller.join()
        val (out, ms) = result!!
        assertTrue(out.isCancelled)
        assertFalse(out.isTimeout)
        assertKilled(out)
        assertTrue("took ${ms}ms", ms < 2000)
    }

    private fun assertKilled(out: ProcessOutput) {
        assertTrue(out.isExitCodeSet)
        assertTrue("exitCode=${out.exitCode}", out.exitCode != 0)
    }

    private fun pidCommand() =
        GeneralCommandLine("sh", "-c", "echo \$\$; exec sleep 30").withCharset(StandardCharsets.UTF_8)

    private fun pidOf(out: ProcessOutput) = out.stdout.lineSequence().first().trim().toLong()

    /** Bounded poll (max 1 s): the process is gone or no longer alive. */
    private fun assertProcessGone(pid: Long) {
        val end = System.nanoTime() + 1_000_000_000L
        while (System.nanoTime() < end) {
            val h = ProcessHandle.of(pid)
            if (!h.isPresent || !h.get().isAlive) return
            Thread.sleep(20)
        }
        fail("process $pid still alive")
    }

    fun testTimeoutKillsProcess() {
        val out = RtlumeStdinProcessRunner.run(pidCommand(), "", 700)
        assertTrue(out.isTimeout)
        assertKilled(out)
        assertProcessGone(pidOf(out))
    }

    fun testTimeoutZeroMeansNoTimeout() {
        val out = RtlumeStdinProcessRunner.run(
            GeneralCommandLine("sh", "-c", "sleep 1; echo done").withCharset(StandardCharsets.UTF_8), "", 0)
        assertFalse(out.isTimeout)
        assertFalse(out.isCancelled)
        assertEquals("done\n", out.stdout)
    }

    fun testFakeClockDrivesDeadline() {
        var t = 0L
        val fake = { t += 1_000_000_000L; t }
        val (out, ms) = timed { RtlumeStdinProcessRunner.run(sleepCommand(), "", 5_000, fake) }
        assertTrue(out.isTimeout)
        assertKilled(out)
        assertTrue("took ${ms}ms", ms < 2000)
    }

    fun testLargeStdinToNonReadingProcessStillTimesOut() {
        var result: Pair<ProcessOutput, Long>? = null
        val big = "x".repeat(1_000_000)
        val t = thread(isDaemon = true) {
            result = timed { RtlumeStdinProcessRunner.run(sleepCommand(), big, 500) }
        }
        t.join(10_000)
        if (t.isAlive) {
            t.interrupt()
            fail("run() hung: stdin write is not protected by the timeout")
        }
        val (out, ms) = result!!
        assertTrue(out.isTimeout)
        assertTrue("took ${ms}ms", ms < 3000)
        // The stdin writer thread must be gone too (bounded poll, max 2 s).
        var leftover = runnerThreadNames()
        for (i in 0 until 100) {
            if (leftover.isEmpty()) break
            Thread.sleep(20)
            leftover = runnerThreadNames()
        }
        if (leftover.isNotEmpty()) fail("threads still inside RtlumeStdinProcessRunner: $leftover")
    }

    /** Frames of the runner and its lambdas; the test class's own name shares the prefix, so exclude it. */
    private fun runnerThreadNames(): List<String> =
        Thread.getAllStackTraces().filter { (_, frames) ->
            frames.any {
                it.className == "dev.rtlume.exec.RtlumeStdinProcessRunner" ||
                    it.className.startsWith("dev.rtlume.exec.RtlumeStdinProcessRunner$")
            }
        }.keys.map { it.name }

    /**
     * Recorded finding: a thread interrupt does NOT make `run()` throw on this platform
     * (`ProcessHandler.waitFor(long)` swallows it), so the F7 `finally` is exercised
     * through another exception that escapes the wait loop: an indicator whose
     * `isCanceled` throws once the process is running.
     */
    fun testExceptionEscapingWaitLoopKillsProcess() {
        val marker = java.io.File.createTempFile("rtlume-pid", ".txt")
        try {
            val cmd = GeneralCommandLine("sh", "-c", "sleep 1; echo \$\$ > '${marker.path}'; exec sleep 30")
                .withCharset(StandardCharsets.UTF_8)
            var armed = false
            val indicator = object : com.intellij.openapi.progress.ProgressIndicator by EmptyProgressIndicator() {
                override fun isCanceled(): Boolean {
                    // Throw only once sh has written its pid, so the process is really running.
                    if (armed && marker.length() > 0) throw IllegalStateException("boom")
                    return false
                }
            }
            var thrown: Throwable? = null
            ProgressManager.getInstance().runProcess({
                armed = true
                try {
                    RtlumeStdinProcessRunner.run(cmd, "", 20_000)
                } catch (e: IllegalStateException) {
                    thrown = e
                } finally {
                    armed = false
                }
            }, indicator)
            assertNotNull(thrown)
            var pid: Long? = null
            val end = System.nanoTime() + 2_000_000_000L
            while (pid == null && System.nanoTime() < end) {
                pid = marker.readText().trim().toLongOrNull()
                if (pid == null) Thread.sleep(20)
            }
            assertNotNull("pid marker never written", pid)
            assertProcessGone(pid!!)
        } finally {
            marker.delete()
        }
    }

    /**
     * Handler whose [createOutputDataReader] stands in for the platform spot where the first
     * `startNotify()` in a JVM throws (PLAN.md M26 problem B). [throwPce] simulates the swallowed
     * exception (termination callback never set); otherwise it records whether `checkCanceled` throws.
     */
    private class FaultyHandler(
        cmd: GeneralCommandLine,
        private val throwPce: Boolean,
        recursiveDestroy: Boolean = true,
    ) : OSProcessHandler(cmd) {
        @Volatile var checkCanceledThrew: Throwable? = null

        init {
            // false: destroyProcess() falls back to Process.destroy() (SIGTERM) instead of
            // force-killing the whole tree, as a soft-kill or SelfKiller handler would.
            setShouldDestroyProcessRecursively(recursiveDestroy)
        }

        override fun createOutputDataReader(): BaseDataReader {
            if (throwPce) throw ProcessCanceledException()
            try {
                ProgressManager.checkCanceled()
            } catch (t: Throwable) {
                checkCanceledThrew = t
                throw t
            }
            return super.createOutputDataReader()
        }
    }

    /** T1: an indicator canceled right after the process is created must not break `startNotify()`. */
    fun testCancelBeforeStartNotifyStillTerminatesHandler() {
        val indicator = EmptyProgressIndicator()
        val cmd = object : GeneralCommandLine("sleep", "30") {
            override fun createProcess(): Process {
                val p = super.createProcess()
                indicator.cancel()
                return p
            }
        }.withCharset(StandardCharsets.UTF_8)
        var handler: FaultyHandler? = null
        var result: Pair<ProcessOutput, Long>? = null
        val worker = thread(isDaemon = true) {
            ProgressManager.getInstance().runProcess({
                result = timed {
                    RtlumeStdinProcessRunner.run(cmd, "", 0, terminationGraceMs = 5_000L,
                        handlerFactory = { FaultyHandler(it, false).also { h -> handler = h } })
                }
            }, indicator)
        }
        worker.join(15_000)
        if (worker.isAlive) {
            worker.interrupt()
            fail("run() hung")
        }
        val h = handler!!
        assertNull("checkCanceled threw inside startNotify: ${h.checkCanceledThrew}", h.checkCanceledThrew)
        val (out, ms) = result!!
        assertTrue(out.isCancelled)
        assertTrue("took ${ms}ms", ms < 10_000)
        assertProcessDeadSoon(h.process)
    }

    /** T2: handler never terminated, process exits by itself, no timeout and no indicator. */
    fun testHandlerNeverTerminatedAfterProcessExitIsAbandoned() {
        var handler: FaultyHandler? = null
        var result: Pair<ProcessOutput, Long>? = null
        var exitSetAtReturn = true
        val worker = thread(isDaemon = true) {
            result = timed {
                RtlumeStdinProcessRunner.run(GeneralCommandLine("true").withCharset(StandardCharsets.UTF_8), "", 0,
                    terminationGraceMs = 300L, handlerFactory = { FaultyHandler(it, true).also { h -> handler = h } })
            }
            exitSetAtReturn = result!!.first.isExitCodeSet
        }
        worker.join(15_000)
        if (worker.isAlive) {
            worker.interrupt()
            fail("run() hung: no grace guard in the wait loop")
        }
        val (out, ms) = result!!
        assertTrue(out.isTimeout)
        assertFalse(out.isCancelled)
        assertTrue("took ${ms}ms", ms < 5000)
        assertFalse("exit code set after abandon", exitSetAtReturn)
        // detachProcess() from RUNNING releases the platform's ProcessWaitFor pooled thread (bounded poll, max 3 s).
        val name = "true"
        var parked = processWaitForThreadNames(name)
        for (i in 0 until 150) {
            if (parked.isEmpty()) break
            Thread.sleep(20)
            parked = processWaitForThreadNames(name)
        }
        if (parked.isNotEmpty()) fail("ProcessWaitFor threads still parked for '$name': $parked")
        // detach fires processTerminated(0); the capturing listener must already be removed.
        assertTrue(handler!!.waitFor(3000))
        assertFalse("detach overwrote exit code", out.isExitCodeSet)
    }

    /**
     * T6: a process that ignores SIGTERM is force-killed when the run gives up. The default
     * OSProcessHandler already SIGKILLs the tree on Unix, so the handler here destroys
     * non-recursively (SIGTERM only); otherwise `trap '' TERM` is never tested.
     */
    fun testSigtermIgnoringProcessIsForceKilledOnAbandon() {
        // Bounded (~30 s) so a hard-killed test JVM cannot leave an unkillable-by-SIGTERM orphan behind.
        val cmd = GeneralCommandLine("sh", "-c", "trap '' TERM; i=0; while [ \$i -lt 30 ]; do sleep 1; i=\$((i+1)); done")
            .withCharset(StandardCharsets.UTF_8)
        var handler: FaultyHandler? = null
        var result: Pair<ProcessOutput, Long>? = null
        val worker = thread(isDaemon = true) {
            result = timed {
                RtlumeStdinProcessRunner.run(cmd, "", 300, terminationGraceMs = 300L,
                    handlerFactory = { FaultyHandler(it, true, recursiveDestroy = false).also { h -> handler = h } })
            }
        }
        try {
            worker.join(15_000)
            if (worker.isAlive) {
                worker.interrupt()
                fail("run() hung")
            }
            val (out, ms) = result!!
            assertTrue("took ${ms}ms", ms < 5000)
            assertTrue(out.isTimeout)
            assertProcessDeadSoon(handler!!.process)
        } finally {
            handler?.process?.destroyForcibly()
        }
    }

    /** T3: handler never terminated after a timeout kill; the post-loop wait is bounded too. */
    fun testHandlerNeverTerminatedAfterTimeoutKillIsBounded() {
        var handler: FaultyHandler? = null
        var result: Pair<ProcessOutput, Long>? = null
        val worker = thread(isDaemon = true) {
            result = timed {
                RtlumeStdinProcessRunner.run(sleepCommand(), "", 300, terminationGraceMs = 300L,
                    handlerFactory = { FaultyHandler(it, true).also { h -> handler = h } })
            }
        }
        worker.join(15_000)
        if (worker.isAlive) {
            worker.interrupt()
            fail("run() hung: waitFor() after the loop is unbounded")
        }
        val (out, ms) = result!!
        assertTrue(out.isTimeout)
        assertTrue("took ${ms}ms", ms < 5000)
        assertProcessDeadSoon(handler!!.process)
    }

    /** T4: canceled and the handler never terminates; reported as canceled (not timeout) and the process is dead. */
    fun testCanceledAndHandlerNeverTerminatedStaysCanceled() {
        val indicator = EmptyProgressIndicator()
        val cmd = object : GeneralCommandLine("sleep", "30") {
            override fun createProcess(): Process {
                val p = super.createProcess()
                indicator.cancel()
                return p
            }
        }.withCharset(StandardCharsets.UTF_8)
        var handler: FaultyHandler? = null
        var result: Pair<ProcessOutput, Long>? = null
        val worker = thread(isDaemon = true) {
            ProgressManager.getInstance().runProcess({
                result = timed {
                    RtlumeStdinProcessRunner.run(cmd, "", 0, terminationGraceMs = 300L,
                        handlerFactory = { FaultyHandler(it, true).also { h -> handler = h } })
                }
            }, indicator)
        }
        worker.join(15_000)
        if (worker.isAlive) {
            worker.interrupt()
            fail("run() hung")
        }
        val (out, ms) = result!!
        assertTrue("isCancelled", out.isCancelled)
        assertFalse("grace expiry must not turn a cancel into a timeout", out.isTimeout)
        assertTrue("took ${ms}ms", ms < 5000)
        assertProcessDeadSoon(handler!!.process)
    }

    /** T5: a slow but legitimate termination (0.8 s) inside the grace window is not abandoned. */
    fun testSlowButLegitimateTerminationIsNotAbandoned() {
        var result: Pair<ProcessOutput, Long>? = null
        val worker = thread(isDaemon = true) {
            result = timed {
                RtlumeStdinProcessRunner.run(GeneralCommandLine("true").withCharset(StandardCharsets.UTF_8), "", 0,
                    terminationGraceMs = 3_000L, handlerFactory = { SlowTerminationHandler(it) })
            }
        }
        worker.join(15_000)
        if (worker.isAlive) {
            worker.interrupt()
            fail("run() hung")
        }
        val (out, ms) = result!!
        assertFalse("misjudged as timeout after ${ms}ms: legitimate slow termination was abandoned", out.isTimeout)
        assertFalse(out.isCancelled)
        assertEquals(0, out.exitCode)
        assertTrue("termination was not delayed: took ${ms}ms", ms >= 700)
    }

    private class SlowTerminationHandler(cmd: GeneralCommandLine) : OSProcessHandler(cmd) {
        override fun onOSProcessTerminated(exitCode: Int) {
            Thread.sleep(800)
            super.onOSProcessTerminated(exitCode)
        }
    }

    /** Bounded poll (max 3 s): the process is no longer alive. */
    private fun assertProcessDeadSoon(process: Process) {
        val end = System.nanoTime() + 3_000_000_000L
        while (process.isAlive && System.nanoTime() < end) Thread.sleep(20)
        assertFalse("process still alive", process.isAlive)
    }

    /**
     * Pooled `ProcessWaitFor` threads whose name contains the file-name part of [exe] (`File(exe).name`).
     * The platform renames them to a presentable command line whose exe part varies with a debug flag,
     * so the full path is not matched.
     */
    private fun processWaitForThreadNames(exe: String): List<String> =
        Thread.getAllStackTraces().filter { (t, frames) ->
            t.name.contains(java.io.File(exe).name) && frames.any { it.className.startsWith("com.intellij.execution.process.ProcessWaitFor") }
        }.keys.map { it.name }
}
