package dev.rtlume.exec

import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * JVM-wide fake executables for tests, one per name.
 *
 * macOS (AppleSystemPolicy -> syspolicyd) assesses every newly created executable on its first exec, in one queue
 * shared with every other build on the machine; the wait has reached tens of seconds and lands inside the
 * product's timeout. So a test must not create a fresh script per case. Here the script is created and exec'd once
 * (warm-up, bounded), and a test only rewrites [install]'s body file, which the script sources: a read, not an exec,
 * so nothing is re-scanned.
 */
class RtlumeSharedFakeExecutable private constructor(name: String) {

    private val home: File = Files.createTempDirectory("rtlume-fake-$name").toFile().canonicalFile
    private val body = File(home, "body.sh")

    /** The script to point a setting at. Same path for the whole JVM. */
    val path: String

    init {
        val script = File(home, name).apply {
            writeText("#!/bin/sh\n. '${body.path}'\n")
            setExecutable(true)
        }
        path = script.path
        Runtime.getRuntime().addShutdownHook(Thread { home.deleteRecursively() })
        body.writeText("exit 3\n")
        val p = ProcessBuilder(path).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        if (!p.waitFor(5, TimeUnit.MINUTES)) {
            p.destroyForcibly()
            error("warm-up exec of $path did not finish in 5 min (macOS exec assessment stuck?)")
        }
        check(p.exitValue() == 3) { "warm-up exec of $path exited ${p.exitValue()}, expected the body's 3" }
    }

    /** Replaces what the script does. [text] is shell, sourced by the script; `exit N` ends the run. */
    fun install(text: String) = body.writeText(text)

    companion object {
        private val instances = ConcurrentHashMap<String, Result<RtlumeSharedFakeExecutable>>()

        /**
         * The same instance for the same [name] for the life of the JVM. A failed warm-up is remembered too, so a
         * stuck exec assessment costs one wait, not one per test (test classes build this in a field initializer).
         */
        fun named(name: String): RtlumeSharedFakeExecutable =
            instances.computeIfAbsent(name) { runCatching { RtlumeSharedFakeExecutable(it) } }.getOrThrow()
    }
}
