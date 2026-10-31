package dev.rtlume.run.iverilog

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * Plain-JUnit test for [RtlumeIverilogProcessHandler]'s stage handoff (PLAN.md
 * §4 M5b 第 1 輪冷讀 item 1): reproduces, deterministically rather than by
 * chance, the race where a Stop lands exactly between the second stage's real
 * OS process being spawned and it becoming `current` - which used to leak
 * that process. Drives real iverilog/vvp (same rule as
 * [RealIverilogRunConfigurationTest]: fails, does not skip, if either binary
 * is missing).
 */
class RtlumeIverilogProcessHandlerTest {

    private val tempDirs = mutableListOf<Path>()

    @After
    fun deleteTempDirs() {
        var failure: Throwable? = null
        for (dir in tempDirs) {
            if (!dir.toFile().deleteRecursively() || Files.exists(dir)) {
                failure = AssertionError("couldn't delete $dir")
            }
        }
        failure?.let { throw it }
    }

    fun executablePath(command: String): String {
        val direct = Path.of("/opt/homebrew/bin", command)
        if (Files.isExecutable(direct)) return direct.toString()
        val onPath = System.getenv("PATH").orEmpty().split(':').map { Path.of(it, command) }.firstOrNull { Files.isExecutable(it) }
        return onPath?.toString() ?: fail("$command not found; this test must fail, not skip.").let { "" }
    }

    @Test
    fun `destroy landing between second stage spawning and becoming current does not leak it`() {
        val dir = Files.createTempDirectory("rtlume-process-handler-race-test").also { tempDirs.add(it) }
        val tb = dir.resolve("tb.sv")
        Files.writeString(
            tb,
            """
            module tb;
                initial begin
                    ${'$'}display("looping forever");
                    forever #1;
                end
            endmodule
            """.trimIndent() + "\n",
        )
        val outVvp = dir.resolve("out.vvp")

        val iverilogPath = executablePath("iverilog")
        val vvpPath = executablePath("vvp")

        val compileStage = GeneralCommandLine(iverilogPath).withWorkDirectory(dir.toFile()).withParameters("-o", outVvp.toString(), tb.toString())
        val runStage = GeneralCommandLine(vvpPath).withWorkDirectory(dir.toFile()).withParameters("-N", outVvp.toString())

        var stageCount = 0
        lateinit var handler: RtlumeIverilogProcessHandler
        val spawnedVvpPids = mutableListOf<Long>()
        val factory: (GeneralCommandLine) -> KillableProcessHandler = { commandLine ->
            val built = KillableProcessHandler(commandLine)
            stageCount++
            if (stageCount == 2) {
                spawnedVvpPids += built.process.pid()
                // Lands exactly between the real vvp process being started
                // (the constructor above already spawned it) and runStage()
                // deciding whether a destroy arrived first - the race this
                // test exists to reproduce.
                handler.destroyProcess()
            }
            built
        }

        handler = RtlumeIverilogProcessHandler(
            stages = listOf(compileStage, runStage),
            handlerFactory = factory,
        )

        try {
            val exitCode = AtomicInteger(Int.MIN_VALUE)
            handler.addProcessListener(
                object : ProcessListener {
                    override fun processTerminated(event: ProcessEvent) {
                        exitCode.set(event.exitCode)
                    }
                },
            )
            handler.startNotify()
            assertTrue("process handler did not terminate", handler.waitFor(30_000))
            assertEquals(1, exitCode.get())

            assertTrue("expected the second stage to actually have been reached", stageCount == 2)
            assertTrue("expected the vvp pid to have been recorded", spawnedVvpPids.isNotEmpty())

            // Give the OS a moment to actually reap/kill; ProcessHandle.isAlive
            // can briefly still report true right after destroy() is issued.
            val stillAlive = waitUntil(5_000) { spawnedVvpPids.none { ProcessHandle.of(it).map { h -> h.isAlive }.orElse(false) } }
            assertTrue("leaked vvp process(es), pid(s): ${spawnedVvpPids.filter { ProcessHandle.of(it).map { h -> h.isAlive }.orElse(false) }}", stillAlive)
        } finally {
            // When the assertion above fails, the leaked vvp runs `forever`;
            // never leave it behind (PLAN.md M5b mutation G3 left one running).
            spawnedVvpPids.forEach { pid -> ProcessHandle.of(pid).ifPresent { it.destroyForcibly() } }
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }
}
