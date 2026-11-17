package dev.rtlume.run.waveform.embedded

import com.google.gson.JsonParser
import junit.framework.TestCase
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** `/v/<vt>/...` and `/wcp/attach` routes of [SurferHttpServer], over raw sockets. */
class SurferHttpChannelRoutesTest : TestCase() {

    private class Raw(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
        fun header(name: String): String? = headers[name.lowercase()]
        val text: String get() = String(body, Charsets.UTF_8)
    }

    private class Rec : ViewerChannel.Listener {
        val events = CopyOnWriteArrayList<String>()

        @Volatile
        var throwOnMessage = false
        override fun onReady(vt: String) {
            events.add("READY $vt")
        }

        override fun onMessage(vt: String, json: String) {
            events.add("MSG $vt $json")
            if (throwOnMessage) throw IllegalStateException("boom")
        }

        override fun onLog(vt: String, text: String) {
            events.add("LOG $vt $text")
        }
    }

    private lateinit var tmp: Path
    private lateinit var dist: Path
    private lateinit var channels: ViewerChannelRegistry
    private val attach = AttachRegistry()
    private lateinit var server: SurferHttpServer
    private var port = 0
    private val rec = Rec()
    private val pool: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "routes-test-client").apply { isDaemon = true } }

    override fun setUp() {
        super.setUp()
        tmp = Files.createTempDirectory("rtlume-chan")
        dist = tmp.resolve("dist")
        EmbeddedTestSupport.writeDist(dist)
        channels = ViewerChannelRegistry(pollTimeoutMillis = 400)
        server = SurferHttpServer({ dist }, WaveFileRegistry(), { "/* HOOK */" }, channels, attach)
        port = server.start()
    }

    override fun tearDown() {
        try {
            pool.shutdownNow()
            if (::channels.isInitialized) channels.closeAll()
        } finally {
            try {
                if (::server.isInitialized) server.stop()
            } finally {
                try {
                    if (::tmp.isInitialized) EmbeddedTestSupport.deleteAndAssertGone(tmp)
                } finally {
                    super.tearDown()
                }
            }
        }
    }

    private fun raw(
        method: String,
        target: String,
        host: String? = "127.0.0.1:$port",
        extra: List<String> = emptyList(),
        body: ByteArray? = null,
        chunked: Boolean = false,
        onPort: Int = port,
        headersOnly: Boolean = false,
        bodyOnSideThread: Boolean = false,
    ): Raw {
        require(!(bodyOnSideThread && chunked)) { "bodyOnSideThread does not support chunked" }
        Socket().use { s ->
            s.soTimeout = 10_000
            s.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), onPort), 10_000)
            val sb = StringBuilder("$method $target HTTP/1.1\r\n")
            if (host != null) sb.append("Host: $host\r\n")
            extra.forEach { sb.append(it).append("\r\n") }
            if (chunked) sb.append("Transfer-Encoding: chunked\r\n")
            else if (body != null) sb.append("Content-Length: ${body.size}\r\n")
            sb.append("Connection: close\r\n\r\n")
            val out = s.getOutputStream()
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            var side: Thread? = null
            if (bodyOnSideThread && body != null && !chunked) {
                side = Thread {
                    try {
                        out.write(body)
                        out.flush()
                    } catch (e: IOException) {
                        // The server answered and closed before the body was fully written.
                    }
                }.apply {
                    isDaemon = true
                    name = "routes-test-body-writer"
                    start()
                }
            }
            try {
                if (body != null && side == null) {
                    if (chunked) {
                        out.write("${Integer.toHexString(body.size)}\r\n".toByteArray(Charsets.ISO_8859_1))
                        out.write(body)
                        out.write("\r\n0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    } else {
                        out.write(body)
                    }
                }
                out.flush()
            } catch (e: IOException) {
                // The server may answer (and close) before an oversized body is fully written.
            }
            val buf = ByteArrayOutputStream()
            try {
                if (headersOnly) {
                    // Stop at the blank line: the JDK server drains an unread body before it closes,
                    // so waiting for EOF would wait for a body that never comes.
                    val ins = s.getInputStream()
                    var run = 0
                    while (run < 4) {
                        val b = ins.read()
                        if (b < 0) break
                        buf.write(b)
                        run = if (b == 13 || (b == 10 && run % 2 == 1)) run + 1 else 0
                    }
                } else {
                    s.getInputStream().transferTo(buf)
                }
            } catch (e: IOException) {
                if (buf.size() == 0) throw e
            }
            if (side != null) {
                // Closing the socket unblocks a writer stuck on a full send buffer.
                s.close()
                side.join(5000)
                assertFalse("body writer thread still running", side.isAlive)
            }
            val all = buf.toByteArray()
            var split = -1
            for (i in 0 until all.size - 3) {
                if (all[i] == 13.toByte() && all[i + 1] == 10.toByte() && all[i + 2] == 13.toByte() && all[i + 3] == 10.toByte()) {
                    split = i
                    break
                }
            }
            assertTrue("no header terminator (got ${all.size} bytes)", split >= 0)
            val lines = String(all, 0, split, Charsets.ISO_8859_1).split("\r\n")
            val status = lines[0].split(" ")[1].toInt()
            val headers = HashMap<String, String>()
            for (l in lines.drop(1)) headers[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim()
            return Raw(status, headers, all.copyOfRange(split + 4, all.size))
        }
    }

    private val ok get() = listOf("Origin: http://127.0.0.1:$port")

    private fun assertCommonHeaders(r: Raw) {
        assertEquals("same-origin", r.header("Cross-Origin-Opener-Policy"))
        assertEquals("require-corp", r.header("Cross-Origin-Embedder-Policy"))
        assertEquals("same-origin", r.header("Cross-Origin-Resource-Policy"))
        assertEquals("no-store", r.header("Cache-Control"))
        assertEquals("nosniff", r.header("X-Content-Type-Options"))
    }

    private fun assertStatus(expected: Int, r: Raw) {
        assertEquals(r.text, expected, r.status)
        assertCommonHeaders(r)
    }

    private fun open(listener: ViewerChannel.Listener = rec): ViewerChannel = channels.open(listener)!!

    /** An opened channel that is ready and accepting; returns it with the ready base. */
    private fun live(): Pair<ViewerChannel, Long> {
        val c = open()
        val base = c.ready()
        c.accept()
        rec.events.clear()
        return c to base
    }

    private fun <T> async(block: () -> T): Future<T> = pool.submit<T> { block() }

    private fun blockedPollers(): Int = Thread.getAllStackTraces().entries.count { (t, st) ->
        t.name.startsWith(SurferHttpServer.THREAD_PREFIX) && t.isAlive &&
            st.any { it.className.endsWith("ViewerChannel") && it.methodName == "poll" }
    }

    private fun waitBlocked(n: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (blockedPollers() < n && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue("expected $n blocked polls, saw ${blockedPollers()}", blockedPollers() >= n)
    }

    private fun json(r: Raw) = JsonParser.parseString(r.text).asJsonObject

    // --- poll ------------------------------------------------------------------------------------

    fun testPollReturnsMessagesVerbatim() {
        val (c, base) = live()
        val tricky = "{\"a\":\"q\\\" \\\\ \n </script> 中文 😀\"}"
        c.send(tricky)
        c.send("{\"n\":2}")
        val r = raw("GET", "/v/${c.vt}/poll?after=$base")
        assertStatus(200, r)
        assertEquals("application/json", r.header("Content-Type"))
        val o = json(r)
        assertEquals(base + 2, o.get("next").asLong)
        val msgs = o.getAsJsonArray("messages")
        assertEquals(2, msgs.size())
        assertTrue(msgs[0].asJsonPrimitive.isString)
        assertEquals(tricky, msgs[0].asString)
        assertEquals("{\"n\":2}", msgs[1].asString)
    }

    fun testPollTimeoutReturnsEmptyAfterWaiting() {
        val (c, base) = live()
        val t0 = System.nanoTime()
        val r = raw("GET", "/v/${c.vt}/poll?after=$base")
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertStatus(200, r)
        assertEquals("""{"next":$base,"messages":[]}""", r.text)
        assertTrue("waited only $ms ms", ms >= 300)
    }

    /**
     * A server whose polls time out after 30 s, so a response inside the 5 s wait can only come from a wakeup
     * (send, supersede, close), never from the poll timing out. Always closed and stopped, even on failure.
     */
    private fun withLongPoll(block: (ViewerChannelRegistry, Int) -> Unit) {
        val reg = ViewerChannelRegistry(pollTimeoutMillis = 30_000)
        val srv = SurferHttpServer({ dist }, WaveFileRegistry(), { "/* HOOK */" }, reg, attach)
        val p = srv.start()
        try {
            block(reg, p)
        } finally {
            try {
                reg.closeAll()
            } finally {
                srv.stop()
            }
        }
    }

    private fun liveOn(reg: ViewerChannelRegistry): Pair<ViewerChannel, Long> {
        val c = reg.open(rec)!!
        val base = c.ready()
        c.accept()
        rec.events.clear()
        return c to base
    }

    fun testSendWhilePollBlockedIsDelivered() = withLongPoll { reg, p ->
        val (c, base) = liveOn(reg)
        val f = async { raw("GET", "/v/${c.vt}/poll?after=$base", host = "127.0.0.1:$p", onPort = p) }
        waitBlocked(1)
        c.send("{\"x\":1}")
        val r = f.get(5, TimeUnit.SECONDS)
        assertStatus(200, r)
        assertEquals("{\"x\":1}", json(r).getAsJsonArray("messages")[0].asString)
    }

    fun testSecondPollSupersedesFirstWith409() = withLongPoll { reg, p ->
        val (c, base) = liveOn(reg)
        val first = async { raw("GET", "/v/${c.vt}/poll?after=$base", host = "127.0.0.1:$p", onPort = p) }
        waitBlocked(1)
        val second = async { raw("GET", "/v/${c.vt}/poll?after=$base", host = "127.0.0.1:$p", onPort = p) }
        val r1 = first.get(5, TimeUnit.SECONDS)
        assertStatus(409, r1)
        assertEquals(0, r1.body.size)
        // The second poll is still blocked; wake it so the test does not wait for the 30 s timeout.
        waitBlocked(1)
        c.send("{\"n\":1}")
        val r2 = second.get(5, TimeUnit.SECONDS)
        assertStatus(200, r2)
        assertEquals("{\"n\":1}", json(r2).getAsJsonArray("messages")[0].asString)
    }

    fun testStaleAfterIs409() {
        val (c, base) = live()
        assertTrue(base >= 1)
        assertStatus(409, raw("GET", "/v/${c.vt}/poll?after=${base - 1}"))
    }

    fun testPollAfterCloseAndCloseWhileBlockedAre404() = withLongPoll { reg, p ->
        val (c, base) = liveOn(reg)
        val f = async { raw("GET", "/v/${c.vt}/poll?after=$base", host = "127.0.0.1:$p", onPort = p) }
        waitBlocked(1)
        reg.close(c.vt)
        assertStatus(404, f.get(5, TimeUnit.SECONDS))
        assertStatus(404, raw("GET", "/v/${c.vt}/poll?after=$base", host = "127.0.0.1:$p", onPort = p))
    }

    fun testPollBadAfterIs400() {
        val (c, _) = live()
        val p = "/v/${c.vt}/poll"
        for (q in listOf("", "?after=", "?after=-1", "?after=x", "?after=1&after=2", "?after=1&x=1", "?x=1", "?after=" + "1".repeat(19))) {
            assertStatus(400, raw("GET", p + q))
        }
        assertStatus(200, raw("GET", "$p?after=999999999999999999"))
    }

    fun testPollUnknownOrMalformedVtIs404() {
        for (vt in listOf("0".repeat(32), "x", "A".repeat(32), "a".repeat(33))) {
            assertStatus(404, raw("GET", "/v/$vt/poll?after=0"))
        }
    }

    fun testPollMethodsOtherThanGetAre405() {
        val (c, _) = live()
        for (m in listOf("HEAD", "POST", "PUT")) {
            assertStatus(405, raw(m, "/v/${c.vt}/poll?after=0", extra = ok, body = if (m == "HEAD") null else ByteArray(0)))
        }
    }

    fun testPollOriginRules() {
        val (c, base) = live()
        assertStatus(200, raw("GET", "/v/${c.vt}/poll?after=$base"))
        assertStatus(403, raw("GET", "/v/${c.vt}/poll?after=$base", extra = listOf("Origin: http://evil.example")))
    }

    // --- ready / up / log --------------------------------------------------------------------

    fun testReadyReturnsBaseAndNotifiesOnce() {
        val c = open()
        val r = raw("POST", "/v/${c.vt}/ready", extra = ok, body = ByteArray(0))
        assertStatus(200, r)
        assertEquals("application/json", r.header("Content-Type"))
        assertEquals("""{"after":1}""", r.text)
        assertEquals(listOf("READY ${c.vt}"), rec.events.toList())
        assertEquals(2L, c.ready())
    }

    fun testUpDeliversUtf8Text() {
        val (c, _) = live()
        val text = "{\"msg\":\"中文\"}"
        assertStatus(204, raw("POST", "/v/${c.vt}/up", extra = ok, body = text.toByteArray()))
        assertEquals(listOf("MSG ${c.vt} $text"), rec.events.toList())
    }

    fun testUpSizeLimit() {
        val (c, _) = live()
        val body = ByteArray(1_048_576) { 'a'.code.toByte() }
        body[0] = 'F'.code.toByte()
        body[body.size - 1] = 'L'.code.toByte()
        assertStatus(204, raw("POST", "/v/${c.vt}/up", extra = ok, body = body))
        assertEquals(1, rec.events.size)
        val prefix = "MSG ${c.vt} "
        val ev = rec.events.toList()[0]
        assertTrue("event does not start with the expected prefix", ev.startsWith(prefix))
        val msg = ev.substring(prefix.length)
        assertEquals(1_048_576, msg.length)
        assertEquals('F', msg.first())
        assertEquals('L', msg.last())
        rec.events.clear()
        // Over the limit: the server answers 413 from the header and closes while the client is still writing
        // the body, which on Linux can surface as a reset. Write the body on a side thread and read the reply.
        assertStatus(
            413,
            raw("POST", "/v/${c.vt}/up", extra = ok, body = ByteArray(1_048_577) { 'a'.code.toByte() }, bodyOnSideThread = true),
        )
        assertEquals(emptyList<String>(), rec.events.toList())
    }

    fun testUpDeclaredHugeLengthIs413WithoutReadingBody() {
        val (c, _) = live()
        val t0 = System.nanoTime()
        assertStatus(413, raw("POST", "/v/${c.vt}/up", extra = ok + "Content-Length: 99999999", headersOnly = true))
        assertTrue("took too long, body was probably read", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 5_000)
        assertEquals(emptyList<String>(), rec.events.toList())
    }

    fun testUpChunkedOverLimitIs413() {
        val (c, _) = live()
        assertStatus(413, raw("POST", "/v/${c.vt}/up", extra = ok, body = ByteArray(1_048_577) { 'a'.code.toByte() }, chunked = true))
        assertEquals(emptyList<String>(), rec.events.toList())
    }

    fun testUpEmptyAndInvalidUtf8Are400() {
        val (c, _) = live()
        assertStatus(400, raw("POST", "/v/${c.vt}/up", extra = ok, body = ByteArray(0)))
        assertStatus(400, raw("POST", "/v/${c.vt}/up", extra = ok, body = byteArrayOf(0xC3.toByte(), 0x28)))
        assertEquals(emptyList<String>(), rec.events.toList())
    }

    fun testUpListenerFailureIs500() {
        val (c, _) = live()
        rec.throwOnMessage = true
        assertStatus(500, raw("POST", "/v/${c.vt}/up", extra = ok, body = "{}".toByteArray()))
        assertEquals(1, server.handlerFailures.get())
    }

    fun testLogRoute() {
        val (c, _) = live()
        assertStatus(204, raw("POST", "/v/${c.vt}/log", extra = ok, body = "hello".toByteArray()))
        assertEquals(listOf("LOG ${c.vt} hello"), rec.events.toList())
        assertStatus(204, raw("POST", "/v/${c.vt}/log", extra = ok, body = ByteArray(4096) { 'a'.code.toByte() }))
        assertStatus(413, raw("POST", "/v/${c.vt}/log", extra = ok, body = ByteArray(4097) { 'a'.code.toByte() }))
        assertStatus(400, raw("POST", "/v/${c.vt}/log", extra = ok, body = ByteArray(0)))
    }

    fun testPostRoutesOriginMethodAndVtChecks() {
        val (c, _) = live()
        val missing = "0".repeat(32)
        for (a in listOf("ready", "up", "log")) {
            val body = "{}".toByteArray()
            assertStatus(403, raw("POST", "/v/${c.vt}/$a", body = body))
            assertStatus(403, raw("POST", "/v/${c.vt}/$a", extra = listOf("Origin: http://evil.example"), body = body))
            assertStatus(405, raw("GET", "/v/${c.vt}/$a", extra = ok))
            assertStatus(404, raw("POST", "/v/$missing/$a", extra = ok, body = body))
            // Origin is checked before the vt lookup.
            assertStatus(403, raw("POST", "/v/$missing/$a", body = body))
        }
        assertEquals(emptyList<String>(), rec.events.toList())
    }

    fun testLocalhostHostAndOriginAccepted() {
        val (c, _) = live()
        val r = raw(
            "POST", "/v/${c.vt}/up", host = "localhost:$port",
            extra = listOf("Origin: http://localhost:$port"), body = "{}".toByteArray(),
        )
        assertStatus(204, r)
    }

    fun testUnknownViewerPathsAre404() {
        val (c, _) = live()
        for (t in listOf("/v/${c.vt}", "/v/${c.vt}/other", "/v/${c.vt}/poll/", "/v/${c.vt}/up/")) {
            assertStatus(404, raw("GET", t))
            assertStatus(404, raw("POST", t, extra = ok, body = ByteArray(0)))
        }
    }

    // --- attach --------------------------------------------------------------------------------

    private fun attachReq(token: String?, query: String = "?port=4567", extra: List<String> = emptyList()) =
        raw("POST", "/wcp/attach$query", extra = (if (token != null) listOf("X-Rtlume-Token: $token") else emptyList()) + extra)

    fun testAttachEmbeddedAndExternal() {
        var seen = -1
        val t = attach.register { p -> seen = p; true }
        val r = attachReq(t) // no Content-Length, no Origin
        assertStatus(200, r)
        assertEquals("text/plain; charset=utf-8", r.header("Content-Type"))
        assertTrue("embedded".toByteArray().contentEquals(r.body))
        assertEquals(4567, seen)
        val t2 = attach.register { false }
        assertTrue("external".toByteArray().contentEquals(attachReq(t2).body))
    }

    fun testAttachTokenIsOneShot() {
        var calls = 0
        val t = attach.register { calls++; true }
        assertEquals("embedded", attachReq(t).text)
        assertEquals("external", attachReq(t).text)
        assertEquals(1, calls)
    }

    fun testAttachTokenChecks() {
        var calls = 0
        val t = attach.register { calls++; true }
        assertStatus(403, attachReq("f".repeat(32)))
        assertStatus(403, attachReq(null))
        assertStatus(403, attachReq(t, extra = listOf("X-Rtlume-Token: ${"f".repeat(32)}")))
        assertEquals(0, calls)
        attach.unregister(t)
        assertStatus(403, attachReq(t))
        assertEquals(0, calls)
    }

    fun testAttachWithOriginIs403AndKeepsToken() {
        var calls = 0
        val t = attach.register { calls++; true }
        assertStatus(403, attachReq(t, extra = ok))
        assertEquals(0, calls)
        assertEquals("embedded", attachReq(t).text)
    }

    fun testAttachBadPortIs400AndKeepsToken() {
        val t = attach.register { true }
        val bad = listOf("", "?port=", "?port=0", "?port=65536", "?port=-1", "?port=abc", "?port=1&port=2", "?port=1&x=1", "?port=123456")
        for (q in bad) assertStatus(400, attachReq(t, q))
        assertEquals("embedded", attachReq(t).text)
        assertStatus(200, attachReq(attach.register { true }, "?port=1"))
        assertStatus(200, attachReq(attach.register { true }, "?port=65535"))
    }

    fun testAttachUnknownTokenWithBadPortIs400() {
        assertStatus(400, attachReq("f".repeat(32), "?port=0"))
    }

    fun testAttachMethodsOtherThanPostAre405() {
        for (m in listOf("GET", "HEAD", "PUT")) assertStatus(405, raw(m, "/wcp/attach?port=1"))
    }

    // --- server level --------------------------------------------------------------------------

    fun testBlockedPollsDoNotStarveOtherRequests() {
        val reg = ViewerChannelRegistry(pollTimeoutMillis = 5000)
        val srv = SurferHttpServer({ dist }, WaveFileRegistry(), { "/* HOOK */" }, reg, attach)
        val p = srv.start()
        try {
            val n = ViewerChannelRegistry.MAX_CHANNELS
            val vts = (0 until n).map { reg.open(rec)!!.vt }
            val futures = vts.map { vt -> async { raw("GET", "/v/$vt/poll?after=0", host = "127.0.0.1:$p", onPort = p) } }
            waitBlocked(n)
            val t0 = System.nanoTime()
            val r = raw("GET", "/surfer/surfer.js", host = "127.0.0.1:$p", onPort = p)
            assertEquals(200, r.status)
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 2_000)
            reg.closeAll()
            for (f in futures) assertEquals(404, f.get(5, TimeUnit.SECONDS).status)
        } finally {
            reg.closeAll()
            srv.stop()
        }
    }

    fun testStopWithBlockedPollEndsCleanly() {
        // 30 s poll timeout against a 5 s wait: only an interrupt (shutdownNow) can end the poll in time.
        val reg = ViewerChannelRegistry(pollTimeoutMillis = 30_000)
        val srv = SurferHttpServer({ dist }, WaveFileRegistry(), { "/* HOOK */" }, reg, attach)
        val p = srv.start()
        server.stop()
        try {
            val vt = reg.open(rec)!!.vt
            val f = async {
                try {
                    raw("GET", "/v/$vt/poll?after=0", host = "127.0.0.1:$p", onPort = p).status
                } catch (e: Throwable) {
                    -1 // connection closed by stop(): also fine
                }
            }
            waitBlocked(1)
            srv.stop()
            f.get(5, TimeUnit.SECONDS)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            fun threads() = Thread.getAllStackTraces().keys.filter { it.name.startsWith(SurferHttpServer.THREAD_PREFIX) && it.isAlive }
            while (threads().isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(50)
            assertEquals(emptyList<Thread>(), threads())
            assertEquals(0, srv.handlerFailures.get())
        } finally {
            reg.closeAll()
            srv.stop()
        }
    }
}
