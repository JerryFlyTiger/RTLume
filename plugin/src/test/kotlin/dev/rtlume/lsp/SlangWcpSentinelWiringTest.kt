package dev.rtlume.lsp

import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import dev.rtlume.lsp.SlangWcpSentinel.State
import dev.rtlume.lsp.encoding.LspTranscodingProcess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real OSProcessHandler around LspTranscodingProcess (as in startServerProcess), driven by a shell writing stderr. */
class SlangWcpSentinelWiringTest {
    private fun run(script: String, expected: State) {
        val cmd = arrayOf("/bin/sh", "-c", "timeout 20 sh -c '$script'")
        val process = LspTranscodingProcess(ProcessBuilder(*cmd).start())
        val handler = OSProcessHandler(process, "sentinel-wiring-test", Charsets.UTF_8)
        val sentinel = attachWcpSentinel(handler)
        try {
            handler.startNotify()
            assertTrue("process exited in time", handler.waitFor(15_000))
            val deadline = System.currentTimeMillis() + 5_000
            while (sentinel.state != expected && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(expected, sentinel.state)
        } finally {
            if (!handler.isProcessTerminated) handler.destroyProcess()
        }
    }

    @Test
    fun stderrSplitAcrossWritesLinks() {
        run("printf \"WCP connection est\" >&2; sleep 0.2; printf \"ablished\\n\" >&2", State.LINKED)
    }

    @Test
    fun stderrDisconnectIsDead() {
        run("printf \"WCP connection established\\nWCP server disconnected\\n\" >&2", State.DEAD)
    }

    /** Calls the attached listener directly, so the text really reaches it (a shell's stdout would die in the framer). */
    private fun deliver(outputType: com.intellij.openapi.util.Key<*>): State {
        val process = LspTranscodingProcess(ProcessBuilder("/bin/sh", "-c", "exit 0").start())
        val listeners = mutableListOf<ProcessListener>()
        // Never started: only captures the listener that attachWcpSentinel registers.
        val spy = object : OSProcessHandler(process, "sentinel-wiring-spy", Charsets.UTF_8) {
            override fun addProcessListener(listener: ProcessListener) {
                listeners.add(listener)
            }
        }
        try {
            val sentinel = attachWcpSentinel(spy)
            assertEquals(1, listeners.size)
            listeners.single().onTextAvailable(ProcessEvent(spy, "WCP server disconnected\n"), outputType)
            return sentinel.state
        } finally {
            process.destroy()
        }
    }

    @Test
    fun stdoutIsNotFed() {
        assertEquals(State.FRESH, deliver(ProcessOutputTypes.STDOUT))
    }

    @Test
    fun stderrIsFedControl() {
        assertEquals(State.DEAD, deliver(ProcessOutputTypes.STDERR))
    }
}
