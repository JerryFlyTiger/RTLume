package dev.rtlume.run.waveform.embedded

import com.google.gson.JsonParser
import junit.framework.TestCase
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** The stall watchdog wired into [SurferHttpServer], over real sockets that stop reading or writing. */
class SurferHttpStallWatchdogTest : TestCase() {

    private class Rec(val onMessageSleepMillis: Long = 0) : ViewerChannel.Listener {
        val events = CopyOnWriteArrayList<String>()
        override fun onReady(vt: String) {
            events.add("READY $vt")
        }

        override fun onMessage(vt: String, json: String) {
            events.add("MSG $vt $json")
            if (onMessageSleepMillis > 0) Thread.sleep(onMessageSleepMillis)
        }

        override fun onLog(vt: String, text: String) {
            events.add("LOG $vt $text")
        }
    }

    /** One server with its own channel registry. */
    private class Fx(val srv: SurferHttpServer, val port: Int, val channels: ViewerChannelRegistry)

    private lateinit var tmp: Path
    private lateinit var dist: Path
    private val waves = WaveFileRegistry()
    private val attach = AttachRegistry()
    private val rec = Rec()
    private val fixtures = CopyOnWriteArrayList<Fx>()
    private val socks = CopyOnWriteArrayList<Socket>()
    private lateinit var fx: Fx

    override fun setUp() {
        super.setUp()
        tmp = Files.createTempDirectory("rtlume-stall")
        dist = tmp.resolve("dist")
        EmbeddedTestSupport.writeDist(dist)
        Files.write(dist.resolve("empty.bin"), ByteArray(0))
        fx = newFx(stall = 300)
    }

    override fun tearDown() {
        try {
            for (s in socks) {
                try {
                    s.close()
                } catch (_: Exception) {
                }
            }
            // Each fixture is stopped on its own; the first failure is rethrown once all are done.
            var first: Throwable? = null
            for (f in fixtures) {
                try {
                    try {
                        f.channels.closeAll()
                    } finally {
                        f.srv.stop()
                    }
                } catch (t: Throwable) {
                    if (first == null) first = t
                }
            }
            first?.let { throw it }
        } finally {
            try {
                if (::tmp.isInitialized) EmbeddedTestSupport.deleteAndAssertGone(tmp)
            } finally {
                super.tearDown()
            }
        }
    }

    private fun newFx(stall: Long?, poll: Long = 400): Fx {
        val reg = ViewerChannelRegistry(pollTimeoutMillis = poll)
        val srv = if (stall == null) {
            SurferHttpServer({ dist }, waves, { "/* HOOK */" }, reg, attach)
        } else {
            SurferHttpServer({ dist }, waves, { "/* HOOK */" }, reg, attach, stall)
        }
        val f = Fx(srv, srv.start(), reg)
        fixtures.add(f)
        return f
    }

    /** Sends the request head (and [body] if given) and returns the still-open socket. */
    private fun hang(
        f: Fx,
        method: String,
        target: String,
        extra: List<String> = emptyList(),
        contentLength: Long? = 99_999_999L,
        body: ByteArray? = null,
        rcvBuf: Int? = null,
    ): Socket {
        val s = Socket()
        socks.add(s)
        if (rcvBuf != null) s.receiveBufferSize = rcvBuf // before connect
        s.soTimeout = 10_000
        s.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), f.port), 10_000)
        val sb = StringBuilder("$method $target HTTP/1.1\r\nHost: 127.0.0.1:${f.port}\r\n")
        extra.forEach { sb.append(it).append("\r\n") }
        if (contentLength != null) sb.append("Content-Length: $contentLength\r\n")
        sb.append("\r\n")
        val out = s.getOutputStream()
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (body != null) out.write(body)
        out.flush()
        return s
    }

    /** Reads up to the end of the header block; returns the status code and the header lines. */
    private fun readHead(ins: InputStream): Pair<Int, List<String>> {
        val buf = ByteArrayOutputStream()
        var run = 0
        while (run < 4) {
            val b = ins.read()
            if (b < 0) break
            buf.write(b)
            run = if (b == 13 || (b == 10 && run % 2 == 1)) run + 1 else 0
        }
        val text = String(buf.toByteArray(), Charsets.ISO_8859_1)
        assertTrue("no complete response head, got: '$text'", text.endsWith("\r\n\r\n"))
        val lines = text.trimEnd().split("\r\n")
        return lines[0].split(" ")[1].toInt() to lines.drop(1)
    }

    private fun readStatus(s: Socket): Int = readHead(s.getInputStream()).first

    private fun busyThreads(): Int = Thread.getAllStackTraces().entries.count { (t, st) ->
        t.name.startsWith(SurferHttpServer.THREAD_PREFIX) && !t.name.endsWith("watchdog") && t.isAlive &&
            st.any { it.className.endsWith("SurferHttpServer") && it.methodName == "handle" }
    }

    private fun waitUntil(what: String, seconds: Long, cond: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (!cond() && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue(what, cond())
    }

    private fun waitBusy(n: Int) = waitUntil("expected >= $n busy workers, saw ${busyThreads()}", 5) { busyThreads() >= n }

    private fun waitReleased() = waitUntil("workers still busy after 10 s: ${busyThreads()}", 10) { busyThreads() == 0 }

    private fun noFailures() {
        for (f in fixtures) assertEquals("handlerFailures", 0, f.srv.handlerFailures.get())
    }

    private val ok get() = listOf("Origin: http://127.0.0.1:${fx.port}")

    private fun liveChannel(f: Fx, listener: ViewerChannel.Listener = rec): Pair<ViewerChannel, Long> {
        val c = f.channels.open(listener)!!
        val base = c.ready()
        c.accept()
        listener.let { (it as? Rec)?.events?.clear() }
        return c to base
    }

    /** E1's technique: [expected] status is read, the worker is busy, then released by exactly one interrupt. */
    private fun stallCase(
        f: Fx,
        label: String,
        method: String,
        target: String,
        expected: Int,
        extra: List<String> = emptyList(),
    ) {
        val before = f.srv.stallInterrupts.get()
        val s = hang(f, method, target, extra)
        assertEquals("$label: status", expected, readStatus(s))
        // A short stall may already have fired by now; either state proves the worker was held.
        waitUntil("$label: expected a busy worker or an interrupt, saw ${busyThreads()}", 5) {
            busyThreads() >= 1 || f.srv.stallInterrupts.get() > before
        }
        waitReleased()
        assertEquals("$label: interrupts", before + 1, f.srv.stallInterrupts.get())
        s.close()
    }

    private fun writeBig(name: String, mib: Int) {
        val chunk = ByteArray(1 shl 20) { (it and 0x7f).toByte() }
        Files.newOutputStream(dist.resolve(name)).use { out -> repeat(mib) { out.write(chunk) } }
    }

    fun testE1_drainOnUnknownRoute() {
        stallCase(fx, "POST /nope", "POST", "/nope", 404)
        noFailures()
    }

    fun testE2_everyResponseShape() {
        val tokenFile = tmp.resolve("a.vcd")
        Files.write(tokenFile, "x".repeat(100).toByteArray())
        val wtoken = waves.register(Any(), tokenFile.toString())
        val vt = fx.channels.open(rec)!!.vt
        val atoken = attach.register { true }
        stallCase(fx, "GET index", "GET", "/surfer/", 200)
        stallCase(fx, "HEAD index", "HEAD", "/surfer/", 200)
        stallCase(fx, "GET static", "GET", "/surfer/surfer.js", 200)
        stallCase(fx, "HEAD static", "HEAD", "/surfer/surfer.js", 200)
        stallCase(fx, "GET empty file", "GET", "/surfer/empty.bin", 200)
        stallCase(fx, "GET /w", "GET", "/w/$wtoken/a.vcd", 200)
        stallCase(fx, "POST ready", "POST", "/v/$vt/ready", 200, ok)
        stallCase(fx, "POST up 413", "POST", "/v/$vt/up", 413, ok)
        stallCase(fx, "POST wcp/attach", "POST", "/wcp/attach?port=5", 200, listOf("X-Rtlume-Token: $atoken"))
        stallCase(fx, "GET poll 400", "GET", "/v/$vt/poll?after=x", 400)
        noFailures()
    }

    fun testE3_readBodyStalls() {
        val (c, _) = liveChannel(fx)
        val s = hang(fx, "POST", "/v/${c.vt}/up", ok, contentLength = 10, body = "abc".toByteArray())
        waitUntil("expected a busy worker or an interrupt, saw ${busyThreads()}", 5) {
            busyThreads() >= 1 || fx.srv.stallInterrupts.get() > 0
        }
        waitReleased()
        assertEquals(1, fx.srv.stallInterrupts.get())
        assertEquals(emptyList<String>(), rec.events.toList())
        // Section 0: the interrupt kills the channel before any status line; the client sees plain EOF.
        assertEquals("expected EOF without a status line", -1, s.getInputStream().read())
        noFailures()
    }

    fun testE4_responseWriteStalls() {
        writeBig("big32.bin", 32)
        val s = hang(fx, "GET", "/surfer/big32.bin", contentLength = null, rcvBuf = 64 * 1024)
        waitBusy(1)
        waitReleased()
        assertEquals(1, fx.srv.stallInterrupts.get())
        s.close()
        noFailures()
    }

    fun testE5_slowButProgressingDownloadIsNotInterrupted() {
        writeBig("big16.bin", 16)
        val f = newFx(stall = 2000)
        val total = 16L shl 20
        val s = hang(f, "GET", "/surfer/big16.bin", contentLength = null, rcvBuf = 64 * 1024)
        val t0 = System.nanoTime()
        val ins = s.getInputStream()
        val (status, headers) = readHead(ins)
        assertEquals(200, status)
        assertTrue(headers.toString(), headers.any { it.equals("Content-Length: $total", ignoreCase = true) })
        var got = 0L
        while (got < total) {
            val chunk = ins.readNBytes(256 * 1024)
            if (chunk.isEmpty()) break
            got += chunk.size
            Thread.sleep(100)
        }
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertEquals("bytes received", total, got)
        assertTrue("download took only $ms ms", ms > 4000)
        assertEquals(0, f.srv.stallInterrupts.get())
        noFailures()
    }

    fun testE6_pollIsExempt() {
        val f = newFx(stall = 300, poll = 1500)
        val (c, base) = liveChannel(f)
        val t0 = System.nanoTime()
        val s = hang(f, "GET", "/v/${c.vt}/poll?after=$base", contentLength = null)
        val ins = s.getInputStream()
        val (status, headers) = readHead(ins)
        // Keep-alive connection: read exactly Content-Length bytes, not to EOF.
        val len = headers.first { it.startsWith("Content-length", ignoreCase = true) }.substringAfter(':').trim().toInt()
        val body = String(ins.readNBytes(len), Charsets.UTF_8)
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertEquals(body, 200, status)
        assertTrue("poll returned after only $ms ms", ms >= 1200)
        assertEquals(0, JsonParser.parseString(body).asJsonObject.getAsJsonArray("messages").size())
        assertEquals(0, f.srv.stallInterrupts.get())
        noFailures()
    }

    fun testE7_slowListenerIsExempt() {
        val slow = Rec(onMessageSleepMillis = 1200)
        val (c, _) = liveChannel(fx, slow)
        val body = """{"a":1}""".toByteArray()
        val s = hang(fx, "POST", "/v/${c.vt}/up", ok, contentLength = body.size.toLong(), body = body)
        assertEquals(204, readStatus(s))
        assertEquals(1, slow.events.size)
        assertEquals(0, fx.srv.stallInterrupts.get())
        noFailures()
    }

    fun testE8_serverHealthyAfterFire() {
        val f = newFx(stall = 300, poll = 200)
        stallCase(f, "POST /nope", "POST", "/nope", 404)
        val (c, base) = liveChannel(f)
        val c2 = f.channels.open(rec)!!
        val sameOrigin = listOf("Origin: http://127.0.0.1:${f.port}")
        repeat(30) { i ->
            val s = hang(f, "POST", "/v/${c2.vt}/ready", sameOrigin, contentLength = 0)
            assertEquals("ready #$i", 200, readStatus(s))
            s.close()
        }
        repeat(3) { i ->
            val s = hang(f, "GET", "/v/${c.vt}/poll?after=$base", contentLength = null)
            assertEquals("poll #$i", 200, readStatus(s))
            s.close()
        }
        assertEquals(1, f.srv.stallInterrupts.get())
        noFailures()
    }

    fun testE9_fullPoolOfStalledConnections() {
        val n = ViewerChannelRegistry.MAX_CHANNELS + 8
        // A longer timeout than the default fixture so that all n connections are busy at the same moment.
        val f = newFx(stall = 3000)
        val conns = (0 until n).map { hang(f, "POST", "/nope") }
        waitUntil("expected $n busy workers, saw ${busyThreads()}", 10) { busyThreads() >= n }
        waitReleased()
        assertEquals(n, f.srv.stallInterrupts.get())
        conns.forEach { it.close() }
        val s = hang(f, "GET", "/surfer/surfer.js", contentLength = null)
        assertEquals(200, readStatus(s))
        noFailures()
    }

    fun testE10_stopReleasesStalledConnection() {
        fx.srv.stop()
        fun threads() = Thread.getAllStackTraces().keys.filter { it.name.startsWith(SurferHttpServer.THREAD_PREFIX) && it.isAlive }
        waitUntil("threads left after stopping the default server: ${threads()}", 5) { threads().isEmpty() }
        val f = newFx(stall = 30_000)
        val s = hang(f, "POST", "/nope")
        assertEquals(404, readStatus(s))
        waitBusy(1)
        f.srv.stop()
        waitUntil("threads still alive after stop(): ${threads().map { it.name }}", 5) { threads().isEmpty() }
        s.close()
        noFailures()
    }

    fun testE11_defaultTimeoutAndWatchdogThread() {
        fx.srv.stop()
        fun dogs() = Thread.getAllStackTraces().keys.filter { it.name == "${SurferHttpServer.THREAD_PREFIX} watchdog" && it.isAlive }
        waitUntil("watchdog threads left after stop: ${dogs()}", 5) { dogs().isEmpty() }
        assertEquals(30_000L, SurferHttpServer.STALL_TIMEOUT_MILLIS)
        val dflt = newFx(stall = null)
        assertEquals(30_000L, dflt.srv.stallTimeoutMillis)
        val d = dogs()
        assertEquals(1, d.size)
        assertTrue(d[0].isDaemon)
        noFailures()
    }

    fun testE12_restartedServerStillWatches() {
        val f1 = fx
        f1.srv.stop()
        // The restarted server listens on a new port; the first Fx is still in fixtures and stop() is idempotent.
        val f = Fx(f1.srv, f1.srv.start(), f1.channels)
        val before = f.srv.stallInterrupts.get()
        val s = hang(f, "POST", "/nope")
        assertEquals(404, readStatus(s))
        waitReleased()
        assertEquals(before + 1, f.srv.stallInterrupts.get())
        s.close()
        noFailures()
    }

    /** Opens a socket (registered for tearDown) with a read timeout. */
    private fun rawSocket(f: Fx, soTimeout: Int = 10_000): Socket {
        val s = Socket()
        socks.add(s)
        s.soTimeout = soTimeout
        s.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), f.port), 10_000)
        return s
    }

    /** Sends [text] as ISO-8859-1 and flushes. */
    private fun sendRaw(s: Socket, text: String) {
        s.getOutputStream().write(text.toByteArray(Charsets.ISO_8859_1))
        s.getOutputStream().flush()
    }

    private fun halfHead(f: Fx) = "GET /surfer/ HTTP/1.1\r\nHost: 127.0.0.1:${f.port}\r\n"

    private fun fullGet(f: Fx) = halfHead(f) + "\r\n"

    /** First 12 frames of one pool worker, for failure messages. */
    private fun workerStack(): String {
        val e = Thread.getAllStackTraces().entries.firstOrNull { (t, _) ->
            t.name.startsWith(SurferHttpServer.THREAD_PREFIX) && !t.name.endsWith("watchdog") && t.isAlive
        } ?: return "(no worker thread)"
        return e.key.name + "\n" + e.value.take(12).joinToString("\n") { "    at $it" }
    }

    /** Reads until EOF or IOException; a read timeout is a failure. */
    private fun assertClosedByServer(label: String, s: Socket) {
        try {
            val r = s.getInputStream().read()
            assertEquals("$label: expected EOF, got byte $r", -1, r)
        } catch (e: java.net.SocketTimeoutException) {
            fail("$label: socket still open after read timeout")
        } catch (_: java.io.IOException) {
        }
    }

    fun testE13_halfRequestHeadsFillingPoolAreInterrupted() {
        val n = ViewerChannelRegistry.MAX_CHANNELS + 8
        val f = newFx(stall = 1500)
        val half = (0 until n).map { rawSocket(f).also { s -> sendRaw(s, halfHead(f)) } }
        val probe = rawSocket(f)
        sendRaw(probe, fullGet(f))
        val status = try {
            readStatus(probe)
        } catch (e: java.io.IOException) {
            fail("25th request got no response (${e.javaClass.simpleName}); interrupts=${f.srv.stallInterrupts.get()}\n${workerStack()}")
            -1
        }
        assertEquals(200, status)
        waitUntil("interrupts ${f.srv.stallInterrupts.get()} != $n", 10) { f.srv.stallInterrupts.get() == n }
        half.forEachIndexed { i, s -> assertClosedByServer("half head #$i", s) }
        noFailures()
    }

    fun testE14_workerIsCleanWhenReusedAfterHeadInterrupt() {
        val f = newFx(stall = 1000)
        val s = rawSocket(f)
        sendRaw(s, halfHead(f))
        waitUntil("interrupts ${f.srv.stallInterrupts.get()} != 1", 10) { f.srv.stallInterrupts.get() == 1 }
        assertClosedByServer("half head", s)
        repeat(40) { i ->
            val c = rawSocket(f)
            sendRaw(c, fullGet(f))
            assertEquals("GET #$i", 200, readStatus(c))
            c.close()
        }
        assertEquals(1, f.srv.stallInterrupts.get())
        noFailures()
    }

    fun testE15_slowHeadWithinTheLimitIsNotInterrupted() {
        val f = newFx(stall = 3000)
        val s = rawSocket(f)
        sendRaw(s, halfHead(f))
        // Scan period is stall/4 (750 ms); 2000 ms spans two scans with slack and stays 1 s under the limit.
        Thread.sleep(2000)
        sendRaw(s, "\r\n")
        assertEquals(200, readStatus(s))
        assertEquals(0, f.srv.stallInterrupts.get())
        noFailures()
    }

    fun testE16_secondRequestOnKeepAliveConnectionIsWatched() {
        val f = newFx(stall = 1000)
        val s = rawSocket(f)
        sendRaw(s, fullGet(f))
        val ins = s.getInputStream()
        val (status, headers) = readHead(ins)
        assertEquals(200, status)
        val len = headers.first { it.startsWith("Content-length", ignoreCase = true) }.substringAfter(':').trim().toInt()
        assertEquals(len, ins.readNBytes(len).size)
        sendRaw(s, halfHead(f))
        waitUntil("interrupts ${f.srv.stallInterrupts.get()} != 1", 10) { f.srv.stallInterrupts.get() == 1 }
        assertClosedByServer("second request", s)
        noFailures()
    }

    fun testE17_requestsRejectedByTheJdkAreCleanedUp() {
        val f = newFx(stall = 3000)
        // Measured on JDK 25.0.4: "BOGUS" is not a request line, the JDK answers (the first read returns a byte of the
        // 400 response) without ever calling handle(), so only afterExecute can clean up the registration.
        val outcomes = sortedSetOf<String>()
        repeat(30) {
            val s = rawSocket(f, soTimeout = 3000)
            sendRaw(s, "BOGUS\r\n\r\n")
            outcomes.add(
                try {
                    val r = s.getInputStream().read()
                    if (r < 0) "EOF" else "byte"
                } catch (e: java.net.SocketTimeoutException) {
                    "timeout"
                } catch (e: java.io.IOException) {
                    "IOException"
                },
            )
            s.close()
        }
        assertTrue("unexpected outcomes $outcomes", outcomes.all { it == "byte" || it == "EOF" })
        repeat(30) { i ->
            val c = rawSocket(f)
            sendRaw(c, fullGet(f))
            assertEquals("GET #$i", 200, readStatus(c))
            c.close()
        }
        assertEquals(0, f.srv.stallInterrupts.get())
        noFailures()
    }
}
