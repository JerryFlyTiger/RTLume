package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.Random
import java.util.concurrent.TimeUnit

class SurferHttpServerTest : TestCase() {

    private class Raw(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
        fun header(name: String): String? = headers[name.lowercase()]
        val text: String get() = String(body, Charsets.UTF_8)
    }

    private lateinit var tmp: Path
    private lateinit var dist: Path
    private lateinit var outside: Path
    private val registry = WaveFileRegistry()
    private var dirRoot: Path? = null
    private lateinit var server: SurferHttpServer
    private var port = 0
    private val owner = Any()

    override fun setUp() {
        super.setUp()
        tmp = Files.createTempDirectory("rtlume-http")
        dist = tmp.resolve("dist")
        EmbeddedTestSupport.writeDist(dist)
        outside = tmp.resolve("outside-secret.txt")
        Files.writeString(outside, "SECRET")
        dirRoot = dist
        server = SurferHttpServer({ dirRoot }, registry, { "/* HOOK */" }, ViewerChannelRegistry(), AttachRegistry())
        port = server.start()
    }

    override fun tearDown() {
        // setUp may have failed half way: do not let an uninitialized lateinit hide the real cause.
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

    private fun raw(
        method: String,
        target: String,
        host: String? = "127.0.0.1:$port",
        extra: List<String> = emptyList(),
    ): Raw {
        Socket().use { s ->
            s.soTimeout = 10_000
            s.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 10_000)
            val sb = StringBuilder("$method $target HTTP/1.1\r\n")
            if (host != null) sb.append("Host: $host\r\n")
            extra.forEach { sb.append(it).append("\r\n") }
            sb.append("Connection: close\r\n\r\n")
            s.getOutputStream().write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            s.getOutputStream().flush()
            val buf = ByteArrayOutputStream()
            s.getInputStream().transferTo(buf)
            val all = buf.toByteArray()
            var split = -1
            for (i in 0 until all.size - 3) {
                if (all[i] == 13.toByte() && all[i + 1] == 10.toByte() && all[i + 2] == 13.toByte() && all[i + 3] == 10.toByte()) {
                    split = i
                    break
                }
            }
            assertTrue("no header terminator", split >= 0)
            val lines = String(all, 0, split, Charsets.ISO_8859_1).split("\r\n")
            val status = lines[0].split(" ")[1].toInt()
            val headers = HashMap<String, String>()
            for (l in lines.drop(1)) headers[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim()
            return Raw(status, headers, all.copyOfRange(split + 4, all.size))
        }
    }

    private fun get(target: String, extra: List<String> = emptyList()) = raw("GET", target, extra = extra)

    private fun assertCommonHeaders(r: Raw) {
        assertEquals("same-origin", r.header("Cross-Origin-Opener-Policy"))
        assertEquals("require-corp", r.header("Cross-Origin-Embedder-Policy"))
        assertEquals("same-origin", r.header("Cross-Origin-Resource-Policy"))
        assertEquals("no-store", r.header("Cache-Control"))
        assertEquals("nosniff", r.header("X-Content-Type-Options"))
    }

    private fun assertStatus(expected: Int, r: Raw) {
        assertEquals(expected, r.status)
        assertCommonHeaders(r)
    }

    private fun waveFile(name: String, bytes: ByteArray): Path =
        tmp.resolve(name).also { Files.write(it, bytes) }

    // --- index.html -------------------------------------------------------------------------

    fun testIndexHtmlRewrittenWithCsp() {
        for (target in listOf("/surfer/index.html", "/surfer/")) {
            val r = get(target)
            assertStatus(200, r)
            assertEquals("text/html; charset=utf-8", r.header("Content-Type"))
            assertEquals(SurferIndexRewriter.CSP, r.header("Content-Security-Policy"))
            assertEquals(SurferIndexRewriter.rewrite(EmbeddedTestSupport.fixtureIndex(), "/* HOOK */"), r.text)
            assertTrue(r.text.contains("/* HOOK */"))
            assertFalse(r.text.contains("goatcounter"))
        }
    }

    fun testIndexHtmlHead() {
        val r = raw("HEAD", "/surfer/index.html")
        assertStatus(200, r)
        assertEquals(0, r.body.size)
        assertEquals(
            SurferIndexRewriter.rewrite(EmbeddedTestSupport.fixtureIndex(), "/* HOOK */")!!.toByteArray().size.toString(),
            r.header("Content-Length"),
        )
    }

    fun testIndexWithoutMarkerIs500AndNotOriginal() {
        Files.writeString(dist.resolve("index.html"), "<html>ORIGINAL-PAGE goatcounter serviceWorker.register</html>")
        val r = get("/surfer/index.html")
        assertStatus(500, r)
        assertFalse(r.text.contains("ORIGINAL-PAGE"))
        assertEquals(0, r.body.size)
        assertNull(r.header("Content-Security-Policy"))
    }

    fun testNullDistRootIs404() {
        dirRoot = null
        assertStatus(404, get("/surfer/index.html"))
        assertStatus(404, get("/surfer/surfer.js"))
    }

    // --- static files -----------------------------------------------------------------------

    fun testStaticFilesTypesAndNoCsp() {
        Files.writeString(dist.resolve("manifest.json"), "{}")
        Files.writeString(dist.resolve("other.bin"), "x")
        for ((path, type) in listOf(
            "surfer.js" to "text/javascript",
            "surfer_bg.wasm" to "application/wasm",
            "manifest.json" to "application/json",
            "other.bin" to "application/octet-stream",
        )) {
            val r = get("/surfer/$path")
            assertStatus(200, r)
            assertEquals(path, type, r.header("Content-Type"))
            assertNull(path, r.header("Content-Security-Policy"))
        }
        assertEquals("export default 1;", get("/surfer/surfer.js").text)
        assertEquals(8, get("/surfer/surfer_bg.wasm").body.size)
    }

    fun testStaticContentTypeTable() {
        for ((name, type) in listOf(
            "a.css" to "text/css",
            "a.ico" to "image/x-icon",
            "a.png" to "image/png",
            "a.svg" to "image/svg+xml",
            "other.html" to "text/html; charset=utf-8",
            "UPPER.JS" to "text/javascript",
            "UPPER.WASM" to "application/wasm",
            "noext" to "application/octet-stream",
        )) {
            Files.writeString(dist.resolve(name), "x")
            val r = get("/surfer/$name")
            assertStatus(200, r)
            assertEquals(name, type, r.header("Content-Type"))
            assertNull(name, r.header("Content-Security-Policy"))
            assertEquals(name, "x", r.text)
        }
    }

    fun testSwJsIs404() {
        Files.writeString(dist.resolve("sw.js"), "SW")
        assertStatus(404, get("/surfer/sw.js"))
    }

    private fun hardLink(link: Path, existing: Path) {
        try {
            Files.createLink(link, existing)
        } catch (e: UnsupportedOperationException) {
            fail("file system has no hard links: $e")
        }
    }

    fun testHardLinkToIndexIsServedRewritten() {
        hardLink(dist.resolve("alias.html"), dist.resolve("index.html"))
        val r = get("/surfer/alias.html")
        assertStatus(200, r)
        assertEquals(SurferIndexRewriter.CSP, r.header("Content-Security-Policy"))
        assertEquals(rewrittenFixture(), r.text)
        assertFalse(r.text.contains("goatcounter"))
    }

    fun testHardLinkToSwJsIs404() {
        Files.writeString(dist.resolve("sw.js"), "SW-ORIGINAL")
        hardLink(dist.resolve("swalias.js"), dist.resolve("sw.js"))
        val r = get("/surfer/swalias.js")
        assertStatus(404, r)
        assertEquals(0, r.body.size)
    }

    fun testDotDotInsideRootIs404() {
        Files.createDirectories(dist.resolve("subdir"))
        val r = get("/surfer/subdir/%2e%2e/surfer.js")
        assertStatus(404, r)
        assertEquals(0, r.body.size)
    }

    fun testFileNameWithBackslashIsNotServed() {
        try {
            Files.writeString(dist.resolve("sub\\x"), "BACKSLASH-CONTENT")
        } catch (e: java.nio.file.InvalidPathException) {
            return // Windows: a backslash is a separator, nothing to test
        }
        val r = get("/surfer/sub%5Cx")
        assertStatus(404, r)
        assertFalse(r.text.contains("BACKSLASH-CONTENT"))
    }

    private fun rewrittenFixture() = SurferIndexRewriter.rewrite(EmbeddedTestSupport.fixtureIndex(), "/* HOOK */")!!

    /** Every spelling must be a 404 (status and body checked, never "200 with the original"). */
    fun testIndexAndSwSpellingBypassesAre404() {
        Files.writeString(dist.resolve("sw.js"), "SW-ORIGINAL")
        val absDist = dist.toRealPath().toString()
        val targets = listOf(
            "/surfer/index.html/",
            "/surfer/index.html%2F",
            "/surfer//$absDist/index.html",
            "/surfer/sw.js/",
            "/surfer/sw.js%2F",
            "/surfer//$absDist/sw.js",
            "/surfer/./index.html",
            "/surfer/sub%5Cx",
            "/surfer/a%00b",
        )
        for (t in targets) {
            val r = get(t)
            assertStatus(404, r)
            assertFalse(t, r.text.contains("goatcounter"))
            assertFalse(t, r.text.contains("SW-ORIGINAL"))
            assertEquals(t, 0, r.body.size)
        }
    }

    fun testUpperCaseNamesFollowFileSystemCaseSensitivity() {
        Files.writeString(dist.resolve("sw.js"), "SW-ORIGINAL")
        val caseInsensitive = Files.exists(dist.resolve("INDEX.HTML"))
        val index = get("/surfer/INDEX.HTML")
        val sw = get("/surfer/SW.JS")
        if (caseInsensitive) {
            assertStatus(200, index)
            assertEquals(rewrittenFixture(), index.text)
            assertTrue(index.text.contains("/* HOOK */"))
            assertFalse(index.text.contains("goatcounter"))
            assertEquals(SurferIndexRewriter.CSP, index.header("Content-Security-Policy"))
            assertStatus(404, sw)
            assertEquals(0, sw.body.size)
        } else {
            assertStatus(404, index)
            assertStatus(404, sw)
        }
    }

    fun testSiblingDirectoryWithSamePrefixIs404() {
        val evil = tmp.resolve("dist-evil")
        Files.createDirectory(evil)
        Files.writeString(evil.resolve("x.js"), "EVIL")
        Files.createSymbolicLink(dist.resolve("evil"), evil)
        val r = get("/surfer/evil/x.js")
        assertStatus(404, r)
        assertFalse(r.text.contains("EVIL"))
    }

    fun testIndexSymlinkToOutsideIs404() {
        val outsideIndex = tmp.resolve("outside-index.html")
        Files.writeString(outsideIndex, EmbeddedTestSupport.fixtureIndex())
        Files.delete(dist.resolve("index.html"))
        Files.createSymbolicLink(dist.resolve("index.html"), outsideIndex)
        for (t in listOf("/surfer/index.html", "/surfer/")) {
            val r = get(t)
            assertStatus(404, r)
            assertEquals(0, r.body.size)
        }
    }

    fun testMissingIndexIs404() {
        Files.delete(dist.resolve("index.html"))
        assertStatus(404, get("/surfer/index.html"))
        assertStatus(404, get("/surfer/"))
    }

    fun testNonUtf8IndexIs500WithEmptyBody() {
        val bad = EmbeddedTestSupport.fixtureIndex().toByteArray(Charsets.UTF_8) + byteArrayOf(0xC3.toByte(), 0x28)
        Files.write(dist.resolve("index.html"), bad)
        val r = get("/surfer/index.html")
        assertStatus(500, r)
        assertEquals(0, r.body.size)
        assertNull(r.header("Content-Security-Policy"))
    }

    fun testBoundToLoopbackOnly() {
        val addr = server.boundAddress!!
        assertTrue(addr.address.isLoopbackAddress)
        assertFalse(addr.address.isAnyLocalAddress)
        assertEquals(port, addr.port)
        server.stop()
        assertNull(server.boundAddress)
    }

    fun testTraversalSymlinkDirectoryMissingAre404() {
        Files.createSymbolicLink(dist.resolve("link.txt"), outside)
        Files.createDirectory(dist.resolve("subdir"))
        val targets = listOf(
            "/surfer/../outside-secret.txt",
            "/surfer/%2e%2e/outside-secret.txt",
            "/surfer/%2E%2E%2Foutside-secret.txt",
            "/surfer/..%2foutside-secret.txt",
            "/surfer/link.txt",
            "/surfer/subdir",
            "/surfer/subdir/",
            "/surfer/nope.js",
        )
        for (t in targets) {
            val r = get(t)
            assertStatus(404, r)
            assertFalse(t, r.text.contains("SECRET"))
        }
    }

    // --- Host / Origin / method ---------------------------------------------------------------

    fun testHostChecks() {
        assertStatus(200, raw("GET", "/surfer/surfer.js", host = "localhost:$port"))
        assertStatus(403, raw("GET", "/surfer/surfer.js", host = "evil.example:$port"))
        assertStatus(403, raw("GET", "/surfer/surfer.js", host = "127.0.0.1:${if (port == 1) 2 else port - 1}"))
        assertStatus(403, raw("GET", "/surfer/surfer.js", host = "127.0.0.1"))
        assertStatus(403, raw("GET", "/surfer/surfer.js", host = null))
        assertStatus(403, raw("GET", "/surfer/surfer.js", host = "127.0.0.1:$port.evil.example"))
    }

    fun testOriginChecks() {
        assertStatus(403, get("/surfer/surfer.js", listOf("Origin: http://evil.example")))
        assertStatus(403, get("/surfer/surfer.js", listOf("Origin: https://127.0.0.1:$port")))
        assertStatus(403, get("/surfer/surfer.js", listOf("Origin: null")))
        assertStatus(200, get("/surfer/surfer.js", listOf("Origin: http://127.0.0.1:$port")))
        assertStatus(
            200,
            raw("GET", "/surfer/surfer.js", host = "localhost:$port", extra = listOf("Origin: http://localhost:$port")),
        )
        assertStatus(
            403,
            raw("GET", "/surfer/surfer.js", host = "localhost:$port", extra = listOf("Origin: http://127.0.0.1:$port")),
        )
    }

    fun testDuplicateHostAndOriginAre403() {
        // First Host valid, second not (and the reverse, and two valid ones): never exactly one Host.
        assertStatus(403, raw("GET", "/surfer/surfer.js", extra = listOf("Host: evil.example")))
        assertStatus(403, raw("GET", "/surfer/surfer.js", host = "evil.example:$port", extra = listOf("Host: 127.0.0.1:$port")))
        assertStatus(403, raw("GET", "/surfer/surfer.js", extra = listOf("Host: 127.0.0.1:$port")))
        val origin = "Origin: http://127.0.0.1:$port"
        assertStatus(403, get("/surfer/surfer.js", listOf(origin, origin)))
        assertStatus(403, get("/surfer/surfer.js", listOf(origin, "Origin: http://evil.example")))
        assertStatus(200, get("/surfer/surfer.js", listOf(origin)))
    }

    fun testNonGetHeadMethodsAre405() {
        assertStatus(405, raw("POST", "/surfer/index.html", extra = listOf("Content-Length: 0")))
        assertStatus(405, raw("PUT", "/surfer/index.html", extra = listOf("Content-Length: 0")))
        assertStatus(405, raw("DELETE", "/surfer/index.html"))
    }

    fun testUnroutedPathsAre404() {
        for (t in listOf("/", "/v/x/poll", "/surfer", "/w", "/w/", "/v", "/v/", "/wcp", "/wcp/attach/", "/wcp/attach/x", "/nope")) {
            assertStatus(404, get(t))
        }
        // An unknown path is 404 whatever the method.
        for (m in listOf("POST", "PUT", "DELETE")) {
            for (t in listOf("/", "/nope", "/surfer")) {
                assertStatus(404, raw(m, t, extra = listOf("Content-Length: 0")))
            }
        }
        for (t in listOf("/v", "/v/", "/wcp", "/wcp/attach/")) {
            assertStatus(404, raw("POST", t, extra = listOf("Content-Length: 0")))
        }
    }

    fun testWaveRouteRejectsOtherMethodsWith405() {
        assertStatus(405, raw("POST", "/w/abc/x.vcd", extra = listOf("Content-Length: 0")))
        assertStatus(405, raw("DELETE", "/w/abc/x.vcd"))
    }

    fun testMalformedPercentEncodingIsRejectedByJdkWith400() {
        // The JDK server rejects an unparsable request URI before any handler runs (so no common headers).
        assertEquals(400, get("/surfer/%zz").status)
    }

    // --- /w/ ----------------------------------------------------------------------------------

    fun testWaveServedByteForByte() {
        val bytes = ByteArray(5000).also { Random(7).nextBytes(it) }
        val f = waveFile("a.fst", bytes)
        val token = registry.register(owner, f.toString())
        val r = get("/w/$token/a.fst")
        assertStatus(200, r)
        assertEquals("application/octet-stream", r.header("Content-Type"))
        assertTrue(bytes.contentEquals(r.body))
        assertNull(r.header("Content-Security-Policy"))
    }

    fun testWaveOddNamesViaUrlMapper() {
        val mapper = WaveUrlMapper(server.origin!!, registry, owner)
        for (name in listOf("with space.vcd", "波形 é.fst", "hash#q?pct%.vcd", "plus+x.vcd")) {
            val bytes = name.toByteArray()
            val f = waveFile(name, bytes)
            val url = mapper.urlFor(f.toString())
            val target = url.removePrefix(server.origin!!)
            val r = get(target)
            assertStatus(200, r)
            assertTrue(name, bytes.contentEquals(r.body))
        }
    }

    fun testWaveNfdNameViaRawPathString() {
        val name = "e\u0301.vcd" // NFD
        val bytes = "NFD-CONTENT".toByteArray()
        Files.write(tmp.resolve(name), bytes)
        // Measured (Temurin 21, macOS): Path.toString() does not normalise Unicode. So this only proves an NFD
        // file name can be sent end to end; it does not tell baseNameOf(raw) apart from path.fileName.
        val mapper = WaveUrlMapper(server.origin!!, registry, owner)
        val url = mapper.urlFor(tmp.toString() + "/" + name)
        val r = get(url.removePrefix(server.origin!!))
        assertStatus(200, r)
        assertTrue(bytes.contentEquals(r.body))
    }

    fun testWaveRawPlusInNameIsLiteral() {
        val bytes = byteArrayOf(4, 5, 6)
        val f = waveFile("plus+x.vcd", bytes)
        val token = registry.register(owner, f.toString())
        val r = get("/w/$token/plus+x.vcd")
        assertStatus(200, r)
        assertTrue(bytes.contentEquals(r.body))
    }

    fun testWaveOddRegisteredPathIs404() {
        val odd = "/tmp/a\u0000b.vcd"
        val token = registry.register(owner, odd) // must not throw
        assertNull(registry.resolve(token))
        assertStatus(404, get("/w/$token/a.vcd"))
        val url = WaveUrlMapper(server.origin!!, registry, owner).urlFor(odd) // must not throw either
        val r = get(url.removePrefix(server.origin!!))
        assertStatus(404, r)
        assertEquals(0, r.body.size)
    }

    fun testWaveUrlDeadAfterReleaseAndMapperForgetsIt() {
        val f = waveFile("m.fst", byteArrayOf(1, 2))
        val mapper = WaveUrlMapper(server.origin!!, registry, owner)
        val url = mapper.urlFor(f.toString())
        assertEquals(f.toString(), mapper.pathFor(url))
        assertStatus(200, get(url.removePrefix(server.origin!!)))
        registry.release(owner)
        assertNull(mapper.pathFor(url))
        assertStatus(404, get(url.removePrefix(server.origin!!)))
    }

    fun testWaveNotFoundCases() {
        val f = waveFile("a.fst", byteArrayOf(1, 2, 3))
        val token = registry.register(owner, f.toString())
        assertStatus(404, get("/w/${"0".repeat(32)}/a.fst"))
        assertStatus(404, get("/w/${token.uppercase()}/a.fst"))
        assertStatus(404, get("/w/${token.dropLast(1)}/a.fst"))
        assertStatus(404, get("/w/not-a-token/a.fst"))
        assertStatus(404, get("/w/$token/b.fst"))
        assertStatus(404, get("/w/$token/"))
        assertStatus(404, get("/w/$token"))
        assertStatus(404, get("/w/$token/a.fst/extra"))
        assertStatus(200, get("/w/$token/a.fst"))
    }

    fun testWaveDirectoryDeletedAndReleased() {
        val dir = tmp.resolve("adir")
        Files.createDirectory(dir)
        val dirToken = registry.register(owner, dir.toString())
        assertStatus(404, get("/w/$dirToken/adir"))

        val f = waveFile("gone.fst", byteArrayOf(9))
        val token = registry.register(owner, f.toString())
        assertStatus(200, get("/w/$token/gone.fst"))
        Files.delete(f)
        assertStatus(404, get("/w/$token/gone.fst"))

        val f2 = waveFile("rel.fst", byteArrayOf(9))
        val token2 = registry.register(owner, f2.toString())
        assertStatus(200, get("/w/$token2/rel.fst"))
        registry.release(owner)
        assertStatus(404, get("/w/$token2/rel.fst"))
    }

    fun testWaveHead() {
        val bytes = ByteArray(1234) { it.toByte() }
        val f = waveFile("h.fst", bytes)
        val token = registry.register(owner, f.toString())
        val r = raw("HEAD", "/w/$token/h.fst")
        assertStatus(200, r)
        assertEquals("1234", r.header("Content-Length"))
        assertEquals(0, r.body.size)
    }

    fun testRangeIgnored() {
        val bytes = ByteArray(100) { it.toByte() }
        val f = waveFile("r.fst", bytes)
        val token = registry.register(owner, f.toString())
        val r = get("/w/$token/r.fst", listOf("Range: bytes=0-9"))
        assertStatus(200, r)
        assertNull(r.header("Content-Range"))
        assertTrue(bytes.contentEquals(r.body))
    }

    fun testEmptyWaveFile() {
        val f = waveFile("empty.fst", ByteArray(0))
        val token = registry.register(owner, f.toString())
        val r = get("/w/$token/empty.fst")
        assertStatus(200, r)
        assertEquals(0, r.body.size)
    }

    fun testLargeFileStreamsIntact() {
        val f = tmp.resolve("big.fst")
        val sizeTarget = 20L * 1024 * 1024 + 123
        val sentDigest = MessageDigest.getInstance("SHA-256")
        val rnd = Random(42)
        val chunk = ByteArray(64 * 1024)
        Files.newOutputStream(f).use { out ->
            var left = sizeTarget
            while (left > 0) {
                rnd.nextBytes(chunk)
                val n = minOf(left, chunk.size.toLong()).toInt()
                out.write(chunk, 0, n)
                sentDigest.update(chunk, 0, n)
                left -= n
            }
        }
        val token = registry.register(owner, f.toString())
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
        try {
            val req = HttpRequest.newBuilder(URI("${server.origin}/w/$token/big.fst")).timeout(Duration.ofSeconds(10)).GET().build()
            // Whole-download bound: a stuck body fails with TimeoutException instead of hanging.
            val resp = client.sendAsync(req, HttpResponse.BodyHandlers.ofByteArray()).get(60, TimeUnit.SECONDS)
            assertEquals(200, resp.statusCode())
            assertEquals(sizeTarget.toString(), resp.headers().firstValue("Content-Length").orElse(null))
            assertEquals(sizeTarget, resp.body().size.toLong())
            val gotDigest = MessageDigest.getInstance("SHA-256").digest(resp.body())
            assertTrue(sentDigest.digest().contentEquals(gotDigest))
        } finally {
            client.shutdownNow()
        }
    }

    // --- copyExactly ----------------------------------------------------------------------------

    private fun copy(source: ByteArray, size: Long): Pair<Long, ByteArray> {
        val out = ByteArrayOutputStream()
        val n = SurferHttpServer.copyExactly(java.io.ByteArrayInputStream(source), out, size)
        return n to out.toByteArray()
    }

    fun testCopyExactlySourceLongerThanSize() {
        val src = ByteArray(1000) { it.toByte() }
        val (n, out) = copy(src, 400)
        assertEquals(400L, n)
        assertTrue(src.copyOf(400).contentEquals(out))
    }

    fun testCopyExactlySourceShorterThanSize() {
        val src = ByteArray(300) { it.toByte() }
        val (n, out) = copy(src, 1000)
        assertEquals(300L, n)
        assertTrue(src.contentEquals(out))
    }

    fun testCopyExactlyZeroSizeWritesNothing() {
        val (n, out) = copy(ByteArray(10) { 1 }, 0)
        assertEquals(0L, n)
        assertEquals(0, out.size)
    }

    fun testCopyExactlyLargerThanBuffer() {
        val size = 3L * SurferHttpServer.COPY_BUFFER + 1
        val src = ByteArray(size.toInt()).also { Random(3).nextBytes(it) }
        val (n, out) = copy(src, size)
        assertEquals(size, n)
        assertTrue(src.contentEquals(out))
    }

    // --- lifecycle ----------------------------------------------------------------------------

    fun testStartTwiceSamePort() {
        assertEquals(port, server.start())
        assertEquals(port, server.port)
        assertEquals("http://127.0.0.1:$port", server.origin)
    }

    private fun serverThreads() = Thread.getAllStackTraces().keys.filter {
        it.name.startsWith("RTLume Surfer HTTP") && it.isAlive
    }

    fun testStopReleasesPortAndThreads() {
        get("/surfer/surfer.js") // make sure at least one worker exists
        assertTrue(serverThreads().isNotEmpty())
        assertTrue(serverThreads().all { it.isDaemon })
        server.stop()
        assertNull(server.port)
        assertNull(server.origin)
        ServerSocket().use { ss ->
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
        }
        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (serverThreads().isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(50)
        assertEquals(emptyList<Thread>(), serverThreads())
        server.stop()
    }
}
