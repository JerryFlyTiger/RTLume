package dev.rtlume.lsp.encoding

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeoutException
import java.util.concurrent.TimeUnit
import junit.framework.TestCase

/** Drives [LspTranscodingProcess] against throwaway child processes (`/bin/cat`, `/bin/sh`); no slang needed. */
class LspTranscodingProcessTest : TestCase() {
    private val started = ArrayList<Process>()

    private fun start(vararg cmd: String): Process =
        ProcessBuilder(*cmd).start().also { started += it }

    private fun wrap(real: Process) = LspTranscodingProcess(real)

    override fun tearDown() {
        try {
            for (p in started) {
                p.destroyForcibly()
                assertTrue("child ${p.pid()} did not die", p.waitFor(10, TimeUnit.SECONDS))
            }
        } finally {
            super.tearDown()
        }
    }

    private fun framed(s: String) = LspMessageFramer.frame(s.toByteArray(Charsets.UTF_8))

    private fun readMessage(input: InputStream): String? {
        val f = LspMessageFramer()
        val buf = ByteArray(1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return null
            val msgs = f.feed(buf, 0, n)
            if (msgs.isNotEmpty()) return String(msgs[0], Charsets.UTF_8)
        }
    }

    fun testCatRoundTripAcrossSplitWrites() {
        val p = wrap(start("/bin/cat"))
        val body = """{"jsonrpc":"2.0","method":"x","params":{"t":"溫度😀"}}"""
        val bytes = framed(body)
        // three writes, cutting inside the header and inside the multi-byte body
        val cut1 = 5
        val cut2 = bytes.size - 4
        p.outputStream.write(bytes, 0, cut1)
        p.outputStream.write(bytes, cut1, cut2 - cut1)
        p.outputStream.flush()
        p.outputStream.write(bytes, cut2, bytes.size - cut2)
        p.outputStream.flush()
        assertEquals(body, readMessage(p.inputStream))
    }

    fun testTwoMessagesInOneWrite() {
        val p = wrap(start("/bin/cat"))
        p.outputStream.write(framed("""{"a":1}""") + framed("""{"b":2}"""))
        p.outputStream.flush()
        assertEquals("""{"a":1}""", readMessage(p.inputStream))
        assertEquals("""{"b":2}""", readMessage(p.inputStream))
    }

    fun testStdoutEofPropagatesWhenStdinClosed() {
        val p = wrap(start("/bin/cat"))
        p.outputStream.close()
        assertEquals(-1, p.inputStream.read())
        assertEquals(0, p.waitFor())
        assertFalse(p.isAlive)
        assertEquals(0, p.exitValue())
        // EOF stays sticky
        assertEquals(-1, p.inputStream.read())
    }

    fun testBadFramingFromClientKillsProcessAndEndsStream() {
        val real = start("/bin/cat")
        val p = wrap(real)
        try {
            p.outputStream.write("garbage without colon\r\n\r\n".toByteArray())
            fail("expected IOException")
        } catch (_: IOException) {
        }
        assertTrue(real.waitFor(10, TimeUnit.SECONDS))
        assertEquals(-1, p.inputStream.read())
        try {
            p.outputStream.write(framed("{}"))
            fail("expected IOException after failure")
        } catch (_: IOException) {
        }
    }

    fun testBadFramingFromServerKillsProcessAndEndsStream() {
        val real = start("/bin/sh", "-c", "printf 'nonsense\\r\\n\\r\\n'; exec sleep 60")
        val p = wrap(real)
        assertEquals(-1, p.inputStream.read())
        assertTrue("server process should have been killed", real.waitFor(10, TimeUnit.SECONDS))
    }

    fun testBadFramingFromServerKillsServerDescendants() {
        // Non-exec shell: the grandchild `sleep` is a descendant of the server process. Handshake: the
        // shell reports the grandchild pid on stderr, then waits for one stdin line before misframing.
        val real = start("/bin/sh", "-c", "sleep 60 & echo \$! >&2; read x; printf 'nonsense\\r\\n\\r\\n'; wait")
        val p = wrap(real)
        var grandchild: Long = -1
        try {
            // bounded read: a collapser that holds the first stderr line back must fail the test, not hang it
            val pidLine = CompletableFuture<String?>()
            Thread {
                try {
                    pidLine.complete(BufferedReader(InputStreamReader(p.errorStream)).readLine())
                } catch (e: Throwable) {
                    pidLine.completeExceptionally(e)
                }
            }.also { it.isDaemon = true }.start()
            try {
                grandchild = pidLine.get(10, TimeUnit.SECONDS)!!.trim().toLong()
            } catch (_: TimeoutException) {
                fail("no grandchild pid on stderr within 10 s: the collapser held the first line back")
            }
            assertTrue("grandchild should be alive before the failure", ProcessHandle.of(grandchild).map { it.isAlive }.orElse(false))
            p.outputStream.write(framed("{}"))
            p.outputStream.flush()
            assertEquals(-1, p.inputStream.read())
            assertTrue("server process should have been killed", real.waitFor(10, TimeUnit.SECONDS))
            val deadline = System.currentTimeMillis() + 10_000
            while (ProcessHandle.of(grandchild).map { it.isAlive }.orElse(false) && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            assertFalse("grandchild $grandchild should have been killed", ProcessHandle.of(grandchild).map { it.isAlive }.orElse(false))
        } finally {
            if (grandchild > 0) ProcessHandle.of(grandchild).ifPresent { it.destroyForcibly() }
            real.toHandle().descendants().forEach { it.destroyForcibly() }
        }
    }

    fun testAvailableCountsQueuedChunkWithoutAnyRead() {
        val p = wrap(start("/bin/cat"))
        val bytes = framed("""{"a":1}""")
        p.outputStream.write(bytes)
        p.outputStream.flush()
        // No read() call: a platform polling available() / ready() must still see data arrive.
        val deadline = System.currentTimeMillis() + 10_000
        while (p.inputStream.available() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(bytes.size, p.inputStream.available())
        // after a partial read, the rest of that chunk is what is available
        val one = ByteArray(3)
        assertEquals(3, p.inputStream.read(one))
        assertEquals(bytes.size - 3, p.inputStream.available())
    }

    fun testEnabledTranscoderExceptionKillsServerAndFailsLaterWrites() {
        val real = start("/bin/cat")
        val transcoder = LspPositionTranscoder()
        val p = LspTranscodingProcess(real, transcoder)
        // cat echoes both frames to stdout, so the transcoder sees them as server output: the initialize
        // request first, then a response with the same id, which enables conversion (no positionEncoding,
        // textDocumentSync 2 downgraded to Full).
        p.outputStream.write(framed("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}"""))
        p.outputStream.write(
            framed("""{"jsonrpc":"2.0","id":1,"result":{"capabilities":{"textDocumentSync":2}}}"""),
        )
        p.outputStream.flush()
        val deadline = System.currentTimeMillis() + 10_000
        while (!transcoder.isEnabled && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("transcoder should have been enabled by the echoed initialize response", transcoder.isEnabled)
        assertTrue(real.isAlive)

        try {
            p.outputStream.write(
                framed(
                    """{"jsonrpc":"2.0","method":"textDocument/didChange","params":{"textDocument":{"uri":"file:///x.sv","version":2},""" +
                        """"contentChanges":[{"range":{"start":{"line":0,"character":0},"end":{"line":0,"character":1}},"text":"a"}]}}""",
                ),
            )
            fail("expected IOException from the incremental didChange")
        } catch (_: IOException) {
        }
        assertTrue("server must be killed when the enabled transcoder throws", real.waitFor(10, TimeUnit.SECONDS))
        try {
            p.outputStream.write(framed("{}"))
            fail("expected IOException after failure")
        } catch (_: IOException) {
        }
    }

    fun testW1StderrRepeatedLinesAreCollapsed() {
        val real = start(
            "/bin/sh", "-c",
            "i=0; while [ \$i -lt 1000 ]; do echo 'WCP select() failure: Bad file descriptor' >&2; i=\$((i+1)); done; echo other >&2",
        )
        try {
            val p = wrap(real)
            assertSame(p.errorStream, p.errorStream)
            val text = String(p.errorStream.readBytes(), Charsets.UTF_8)
            assertEquals(
                "WCP select() failure: Bad file descriptor\n" +
                    "[RTLume] previous line repeated 999 more times\n" +
                    "other\n",
                text,
            )
            assertTrue(real.waitFor(10, TimeUnit.SECONDS))
        } finally {
            real.destroyForcibly()
        }
    }

    fun testDelegation() {
        val real = start("/bin/cat")
        val p = wrap(real)
        assertEquals(real.pid(), p.pid())
        assertEquals(real.pid(), p.toHandle().pid())
        assertTrue(p.isAlive)
        assertNotSame(real.errorStream, p.errorStream) // wrapped, no longer the raw stream
        assertEquals(real.supportsNormalTermination(), p.supportsNormalTermination())
        assertFalse(p.waitFor(100, TimeUnit.MILLISECONDS))
        val exit = p.onExit()
        assertFalse(exit.isDone)
        assertSame(p, p.destroyForcibly())
        assertSame(p, exit.get(10, TimeUnit.SECONDS))
        assertFalse(p.isAlive)
        assertEquals(real.exitValue(), p.exitValue())
    }
}
