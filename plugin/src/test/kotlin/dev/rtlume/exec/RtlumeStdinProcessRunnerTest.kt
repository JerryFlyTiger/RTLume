package dev.rtlume.exec

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.execution.process.ProcessOutput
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
        val canceller = thread {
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
        val t = thread {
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
}
