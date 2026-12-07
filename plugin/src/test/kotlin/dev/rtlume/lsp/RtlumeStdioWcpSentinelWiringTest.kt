package dev.rtlume.lsp

import com.intellij.execution.ExecutionException
import com.intellij.execution.process.BaseProcessHandler
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.SlangWcpSentinel.State
import dev.rtlume.run.waveform.RtlumeWaveformOpener
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * M33 S1 fix: pins the wiring in [RtlumeLspClientDescriptor.startServerProcess] (StdIO branch) through the real
 * platform StdIO path. The python server writes slang's WCP lines to stderr; the descriptor's sentinel must see
 * them, which also shows that the platform does not steal the process's errorStream.
 * Own script (`stdio_fake_server.py` name so the base class leak check sees it), own temp dir, removed in `finally`.
 */
class RtlumeStdioWcpSentinelWiringTest : RtlumeHeavyLspTestCase() {

    private fun <T> withScript(content: String = SCRIPT, body: (Path) -> T): T {
        val dir = Files.createTempDirectory("rtlume-wcp-stdio").toFile().canonicalFile.toPath()
        try {
            val script = dir.resolve("stdio_fake_server.py")
            Files.writeString(script, content)
            check(script.toFile().setExecutable(true)) { "could not make the fake server executable" }
            // First exec of a fresh script can stall on macOS; warm up with a bounded run (exits on stdin EOF).
            val p = ProcessBuilder(script.toString())
                .redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null")))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            if (!p.waitFor(120, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                error("warm-up exec of $script did not finish")
            }
            check(p.exitValue() == 0) { "python3 暖機失敗: exit ${p.exitValue()} for $script" }
            return body(script)
        } finally {
            check(dir.toFile().deleteRecursively()) { "could not delete $dir" }
        }
    }

    fun testStderrLinesReachDescriptorSentinelThroughPlatformStdIo() {
        withScript { script ->
            RtlumeLspIntegrationProvider.testDescriptorFactory = { project -> RtlumeLspClientDescriptor(project, script.toString()) }
            val psi = myFixture.addFileToProject("wcp_sentinel.sv", "wire a;\n")
            myFixture.configureFromExistingVirtualFile(psi.virtualFile)
            openFileAndWaitForLspClient(psi.virtualFile)
            val descriptor = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)
                .first().descriptor as RtlumeLspClientDescriptor
            PlatformTestUtil.waitWithEventsDispatching(
                "sentinel never became DEAD; wcpSentinel=${descriptor.wcpSentinel?.state}",
                { descriptor.wcpSentinel?.state == State.DEAD },
                20,
            )
            assertNotNull(descriptor.wcpSentinel)
            // The production lookup (no test seam) must hand the opener this same sentinel.
            assertNull(RtlumeWaveformOpener.testWcpSentinelSource)
            val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
            val viaOpener = RtlumeWaveformOpener.wcpSentinel(client)
            assertNotNull(viaOpener)
            assertSame(descriptor.wcpSentinel, viaOpener)
        }
    }

    /** W1: darkfield restarts slang under one stderr; the second `Server started` line must take DEAD back to FRESH. */
    fun testSecondStartedLineResetsSentinelToFresh() {
        val markerDir = Files.createTempDirectory("rtlume-wcp-marker").toFile().canonicalFile.toPath()
        try {
            val marker = markerDir.resolve("go")
            withScript(RESTART_SCRIPT.replace("@MARKER@", marker.toString())) { script ->
                RtlumeLspIntegrationProvider.testDescriptorFactory = { project -> RtlumeLspClientDescriptor(project, script.toString()) }
                val psi = myFixture.addFileToProject("wcp_sentinel_restart.sv", "wire a;\n")
                myFixture.configureFromExistingVirtualFile(psi.virtualFile)
                openFileAndWaitForLspClient(psi.virtualFile)
                val descriptor = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)
                    .first().descriptor as RtlumeLspClientDescriptor
                // Pin the instance before the first wait: both waits and the reset must see this sentinel, not a replacement.
                val sentinel = descriptor.wcpSentinel!!
                PlatformTestUtil.waitWithEventsDispatching(
                    "sentinel never became DEAD; sentinel=${sentinel.state}",
                    { sentinel.state == State.DEAD },
                    20,
                )
                // The restart lines are already written; only now let the second STARTED line out.
                Files.writeString(marker, "go")
                PlatformTestUtil.waitWithEventsDispatching(
                    "sentinel never went back to FRESH; sentinel=${sentinel.state}",
                    { sentinel.state == State.FRESH },
                    20,
                )
                assertSame(sentinel, descriptor.wcpSentinel)
            }
        } finally {
            check(markerDir.toFile().deleteRecursively()) { "could not delete $markerDir" }
        }
    }

    fun testEachStartServerProcessCreatesAFreshSentinel() {
        withScript { script ->
            val descriptor = RtlumeLspClientDescriptor(project, script.toString())
            assertNull(descriptor.wcpSentinel)
            var h1: BaseProcessHandler<*>? = null
            var h2: BaseProcessHandler<*>? = null
            try {
                h1 = descriptor.startServerProcess()
                val s1 = descriptor.wcpSentinel
                h2 = descriptor.startServerProcess()
                h1.startNotify()
                h2.startNotify()
                val s2 = descriptor.wcpSentinel
                assertNotNull(s1)
                assertNotNull(s2)
                assertNotSame(s1, s2)
            } finally {
                h1?.destroyProcess()
                h2?.destroyProcess()
                val done1 = h1?.waitFor(10_000) ?: true
                val done2 = h2?.waitFor(10_000) ?: true
                assertTrue("server process 1 did not exit", done1)
                assertTrue("server process 2 did not exit", done2)
            }
        }
    }

    fun testFailedRestartClearsSentinel() {
        withScript { script ->
            val descriptor = RtlumeLspClientDescriptor(project, script.toString())
            var h1: BaseProcessHandler<*>? = null
            try {
                h1 = descriptor.startServerProcess()
                h1.startNotify() // waitFor() only returns once the handler has been started
                assertNotNull(descriptor.wcpSentinel)
                // h1 is a live process reading stdin; a non-executable script makes the second exec fail (EACCES) without a race.
                check(script.toFile().setExecutable(false)) { "could not clear the executable bit" }
                try {
                    descriptor.startServerProcess().destroyProcess()
                    fail("second start with the script not executable should have failed")
                } catch (_: ExecutionException) {
                    // expected
                }
                assertNull("a failed start must not leave the previous sentinel", descriptor.wcpSentinel)
            } finally {
                h1?.destroyProcess()
                assertTrue("server process 1 did not exit", h1?.waitFor(10_000) ?: true)
            }
        }
    }

    private companion object {
        /** Same server as [SCRIPT], but writes a restart sequence and releases the second STARTED line only when `@MARKER@` exists (bounded wait). */
        val RESTART_SCRIPT: String get() = run {
            val lines = SCRIPT.lines().toMutableList()
            val start = lines.indexOfFirst { it.startsWith("sys.stderr.write(\"WCP connection established") }
            val end = lines.indexOfFirst { it.startsWith("stdin = sys.stdin.buffer") }
            val prologue = """import os
import threading
import time

for text in (
    "INFO: Server started with pid: 1",
    "WCP connection established",
    "WCP server disconnected",
    "darkfield-lsp: slang-server 結束了（stdout 關閉，exit status 9）",
    "darkfield-lsp: slang-server 重新啟動了",
):
    sys.stderr.write(text + "\n")
    sys.stderr.flush()


def release_second_start():
    deadline = time.time() + 120
    while time.time() < deadline:
        if os.path.exists("@MARKER@"):
            sys.stderr.write("INFO: Server started with pid: 2\n")
            sys.stderr.flush()
            return
        time.sleep(0.05)


threading.Thread(target=release_second_start, daemon=True).start()"""
            (lines.subList(0, start) + prologue.lines() + lines.subList(end, lines.size)).joinToString("\n")
        }

        val SCRIPT = """#!/usr/bin/env python3
import json
import sys

sys.stderr.write("WCP connection established\n")
sys.stderr.flush()
sys.stderr.write("WCP server disconnected\n")
sys.stderr.flush()
stdin = sys.stdin.buffer
stdout = sys.stdout.buffer


def read_message():
    length = None
    while True:
        line = stdin.readline()
        if not line:
            return None
        line = line.strip()
        if not line:
            break
        name, _, value = line.decode("ascii", "replace").partition(":")
        if name.lower() == "content-length":
            length = int(value.strip())
    if length is None:
        return None
    body = stdin.read(length)
    if len(body) < length:
        return None
    return json.loads(body.decode("utf-8"))


while True:
    msg = read_message()
    if msg is None or msg.get("method") == "exit":
        break
    if "id" in msg and msg.get("method") is not None:
        result = {"capabilities": {}} if msg["method"] == "initialize" else None
        body = json.dumps({"jsonrpc": "2.0", "id": msg["id"], "result": result}).encode("utf-8")
        stdout.write(b"Content-Length: " + str(len(body)).encode("ascii") + b"\r\n\r\n" + body)
        stdout.flush()
"""
    }
}
