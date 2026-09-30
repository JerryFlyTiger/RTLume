package dev.rtlume.exec

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Runs `<executable> --version` once per path per test JVM, so macOS
 * Gatekeeper (syspolicyd) finishes its first-exec scan *before* a real-verible
 * test starts (PLAN.md M9).
 *
 * Gatekeeper scans a not-yet-judged binary before letting exec proceed, through
 * one machine-wide queue. That wait lands inside the product's `waitFor`, counts
 * against the 5 s lint / 8 s format timeout, and made the real-verible tests
 * occasionally see an empty result. Warming up moves the queueing outside the
 * product's timeout clock.
 *
 * A non-zero exit code is not a failure: only getting through exec matters.
 */
object RtlumeExecutableWarmup {

    private const val WARMUP_TIMEOUT_SECONDS = 120L

    private val warmed = ConcurrentHashMap.newKeySet<String>()

    /** Failures are cached too, so a broken executable costs one wait, not one per test. */
    private val failed = ConcurrentHashMap<String, Throwable>()

    fun warmUp(executable: String) {
        if (executable in warmed) return
        failed[executable]?.let {
            throw AssertionError("warm-up of $executable failed earlier in this JVM: ${it.message}", it)
        }
        try {
            doWarmUp(executable)
        } catch (t: Throwable) {
            failed[executable] = t
            throw t
        }
    }

    private fun doWarmUp(executable: String) {
        val name = executable.substringAfterLast('/')
        val started = System.nanoTime()
        val process = ProcessBuilder(executable, "--version")
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()
        if (!process.waitFor(WARMUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw AssertionError(
                "$name --version did not finish within ${WARMUP_TIMEOUT_SECONDS}s; " +
                    "possibly macOS Gatekeeper (syspolicyd) scan queueing, see PLAN.md M9",
            )
        }
        // Remember only after a successful run: a failed start() or a timeout must not
        // make later tests in this JVM skip the warm-up. Concurrent duplicates are fine.
        warmed.add(executable)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        val exit = process.exitValue()
        val exitNote = if (exit == 0) "" else " (exit code $exit)"
        System.err.println("[RtlumeExecutableWarmup] $name --version took $elapsedMs ms$exitNote")
    }
}
