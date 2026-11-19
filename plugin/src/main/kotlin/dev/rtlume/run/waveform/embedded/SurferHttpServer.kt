package dev.rtlume.run.waveform.embedded

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.intellij.openapi.diagnostic.Logger
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Loopback-only HTTP server for the embedded Surfer viewer (architect.md section 5):
 *  - `GET|HEAD /surfer/...`: the Surfer dist; `GET|HEAD /w/<token>/<basename>`: registered waveform files.
 *  - `GET /v/<vt>/poll?after=N`: long poll of the viewer channel; `POST /v/<vt>/up|ready|log`: page to IDE.
 *  - `POST /wcp/attach?port=P` with `X-Rtlume-Token`: one-shot attach for the shim (no Origin allowed).
 *
 * Each route checks its own method. Unknown paths answer 404 whatever the method. No Range support.
 *
 * The JDK `HttpServer` has no I/O timeouts, so a stalled client could hold a worker thread forever. A
 * [StallWatchdog] interrupts a worker thread that is stuck in client I/O for at least [stallTimeoutMillis]
 * (30 s by default):
 *  - Reading the request line and headers, reading a request body and draining an unread body are capped as a whole
 *    step: a client that keeps sending bytes slowly is still cut off.
 *  - Writing a response is cut only when it makes no progress; progress is one write of at most 64 KiB, so a download
 *    that keeps moving is never interrupted.
 *  - Long polls and channel listeners run outside the watched sections and are exempt. An idle keep-alive connection
 *    does not occupy a worker thread.
 * Known limitation: this stops one connection from holding a thread forever; a local process that keeps
 * reconnecting can still occupy the whole pool.
 */
class SurferHttpServer(
    private val distRoot: () -> Path?,
    private val registry: WaveFileRegistry,
    private val hookJs: () -> String,
    private val channels: ViewerChannelRegistry,
    private val attach: AttachRegistry,
    stallTimeoutMillis: Long = STALL_TIMEOUT_MILLIS,
) {
    private val watchdog = StallWatchdog(stallTimeoutMillis)

    /** The stall timeout in effect; for tests. */
    internal val stallTimeoutMillis: Long get() = watchdog.stallTimeoutMillis

    /** Number of exchanges the watchdog interrupted; for tests. */
    internal val stallInterrupts: AtomicInteger get() = watchdog.interrupts

    private var server: HttpServer? = null
    private var executor: ThreadPoolExecutor? = null

    @Volatile
    var port: Int? = null
        private set

    /** The address the listening socket is actually bound to (loopback only), or null when stopped. */
    @Volatile
    var boundAddress: InetSocketAddress? = null
        private set

    /** Counts exchanges that ended in the `Throwable` branch of [handle]; for tests. */
    internal val handlerFailures = AtomicInteger()

    val origin: String? get() = port?.let { "http://127.0.0.1:$it" }

    @Synchronized
    fun start(): Int {
        port?.let { return it }
        val threadNumber = AtomicInteger()
        val pool = object : ThreadPoolExecutor(
            MAX_THREADS, MAX_THREADS, 30, TimeUnit.SECONDS, LinkedBlockingQueue(),
            { r -> Thread(r, "$THREAD_PREFIX ${threadNumber.incrementAndGet()}").apply { isDaemon = true } },
        ) {
            // The JDK reads the request line and headers on the worker thread before handle() runs, so the
            // watched section starts here and handle() leaves it once the head is read.
            override fun beforeExecute(t: Thread, r: Runnable) {
                watchdog.open(HEAD_LABEL)
                watchdog.enter()
                super.beforeExecute(t, r)
            }

            override fun afterExecute(r: Runnable, t: Throwable?) {
                super.afterExecute(r, t)
                // leave ends the head section under the entry lock (and clears the flag if the watchdog fired) on paths
                // that never reached handle; close then unregisters.
                try {
                    watchdog.leave()
                } finally {
                    watchdog.close()
                }
            }
        }
        pool.allowCoreThreadTimeOut(true)
        val s = try {
            HttpServer.create(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 0)
        } catch (e: Exception) {
            pool.shutdownNow()
            throw e
        }
        s.executor = pool
        s.createContext("/") { ex -> handle(ex) }
        s.start()
        watchdog.startTimer("$THREAD_PREFIX watchdog")
        server = s
        executor = pool
        boundAddress = s.address
        port = s.address.port
        return s.address.port
    }

    @Synchronized
    fun stop() {
        val s = server
        val pool = executor
        server = null
        executor = null
        port = null
        boundAddress = null
        s?.stop(0)
        pool?.shutdownNow()
        watchdog.stopTimer()
    }

    private fun handle(ex: HttpExchange) {
        // The head is read: leave() ends the head section here and clears the flag if the watchdog fired. afterExecute
        // only covers paths where handle is never called, and unregisters the thread.
        watchdog.leave()
        watchdog.relabel(routeLabel(ex))
        try {
            route(ex)
        } catch (e: IOException) {
            // Typically the client went away while the body was being written.
            LOG.debug("Surfer HTTP client I/O ended for ${ex.requestMethod} ${routeLabel(ex)}: ${e.javaClass.simpleName}")
            tryRespond500(ex)
        } catch (e: Throwable) {
            handlerFailures.incrementAndGet()
            LOG.warn("Surfer HTTP handler failed for ${ex.requestMethod} ${routeLabel(ex)}", e)
            tryRespond500(ex)
        } finally {
            try {
                watchdog.io { ex.close() }
            } catch (_: StallWatchdog.StalledException) {
                // the watchdog already closed the connection by interrupting the drain
            }
        }
    }

    private fun tryRespond500(ex: HttpExchange) {
        try {
            respondEmpty(ex, 500)
        } catch (_: Throwable) {
            // headers were already sent or the peer is gone
        }
    }

    /** Route prefix only: a `/w/` path carries a bearer token that must not reach idea.log. */
    private fun routeLabel(ex: HttpExchange): String {
        val p = ex.requestURI.rawPath ?: return "(other)"
        return when {
            p == "/surfer" || p.startsWith("/surfer/") -> "/surfer"
            p == "/w" || p.startsWith("/w/") -> "/w"
            p == "/v" || p.startsWith("/v/") -> "/v"
            p == "/wcp" || p.startsWith("/wcp/") -> "/wcp"
            else -> "(other)"
        }
    }

    private fun route(ex: HttpExchange) {
        val listenPort = port ?: return respondEmpty(ex, 404)
        val hosts = ex.requestHeaders["Host"]
        if (hosts == null || hosts.size != 1) return respondEmpty(ex, 403)
        val host = hosts[0]
        if (host != "127.0.0.1:$listenPort" && host != "localhost:$listenPort") return respondEmpty(ex, 403)
        val origins = ex.requestHeaders["Origin"]
        if (origins != null && origins.size > 1) return respondEmpty(ex, 403)
        val originHeader = origins?.firstOrNull()
        if (originHeader != null && originHeader != "http://$host") return respondEmpty(ex, 403)
        val method = ex.requestMethod
        val head = method == "HEAD"
        val readOnly = head || method == "GET"

        val rawPath = ex.requestURI.rawPath ?: return respondEmpty(ex, 404)
        when {
            rawPath == "/surfer" -> respondEmpty(ex, 404)
            rawPath.startsWith("/surfer/") ->
                if (readOnly) serveSurfer(ex, rawPath.removePrefix("/surfer/"), head) else respondEmpty(ex, 405)
            rawPath.startsWith("/w/") ->
                if (readOnly) serveWave(ex, rawPath.removePrefix("/w/"), head) else respondEmpty(ex, 405)
            rawPath.startsWith("/v/") -> routeViewer(ex, rawPath.removePrefix("/v/"), method, originHeader)
            rawPath == "/wcp/attach" -> serveAttach(ex, method, originHeader)
            else -> respondEmpty(ex, 404)
        }
    }

    /** `/v/<vt>/<action>`: exactly two segments after the prefix. The vt is not decoded. */
    private fun routeViewer(ex: HttpExchange, rest: String, method: String, originHeader: String?) {
        val parts = rest.split("/")
        if (parts.size != 2) return respondEmpty(ex, 404)
        val action = parts[1]
        val allowed = when (action) {
            "poll" -> "GET"
            "up", "ready", "log" -> "POST"
            else -> return respondEmpty(ex, 404)
        }
        if (method != allowed) return respondEmpty(ex, 405)
        if (method == "POST" && originHeader == null) return respondEmpty(ex, 403)
        val channel = channels.get(parts[0]) ?: return respondEmpty(ex, 404)
        when (action) {
            "poll" -> servePoll(ex, channel)
            "ready" -> {
                val base = channel.ready()
                respondJson(ex, """{"after":$base}""")
            }
            "up" -> {
                val text = readText(ex, MAX_UP_BYTES) ?: return
                channel.up(text)
                respondEmpty(ex, 204)
            }
            else -> {
                val text = readText(ex, MAX_LOG_BYTES) ?: return
                channel.log(text)
                respondEmpty(ex, 204)
            }
        }
    }

    private fun servePoll(ex: HttpExchange, channel: ViewerChannel) {
        val query = ex.requestURI.rawQuery
        if (query == null || !POLL_QUERY.matches(query)) return respondEmpty(ex, 400)
        val after = query.removePrefix("after=").toLong()
        val result = try {
            channel.poll(after)
        } catch (e: InterruptedException) {
            // stop() interrupts blocked polls; that is an orderly end, not a handler failure.
            LOG.debug("Surfer HTTP poll interrupted")
            try {
                respondEmpty(ex, 503)
            } catch (_: Throwable) {
                // peer gone or headers already sent
            }
            return
        }
        when (result) {
            is ViewerChannel.PollResult.Messages -> {
                val arr = JsonArray()
                result.messages.forEach { arr.add(JsonPrimitive(it)) }
                val obj = JsonObject()
                obj.addProperty("next", result.next)
                obj.add("messages", arr)
                respondJson(ex, obj.toString())
            }
            ViewerChannel.PollResult.Superseded -> respondEmpty(ex, 409)
            ViewerChannel.PollResult.Closed -> respondEmpty(ex, 404)
        }
    }

    /**
     * Reads a bounded, non-empty, strictly UTF-8 request body. Answers 413 or 400 itself and
     * returns null in those cases.
     */
    private fun readText(ex: HttpExchange, limit: Int): String? {
        val declared = ex.requestHeaders.getFirst("Content-Length")?.trim()?.toLongOrNull()
        if (declared != null && declared > limit) {
            respondEmpty(ex, 413)
            return null
        }
        val bytes = watchdog.io { ex.requestBody.readNBytes(limit + 1) }
        if (bytes.size > limit) {
            respondEmpty(ex, 413)
            return null
        }
        if (bytes.isEmpty()) {
            respondEmpty(ex, 400)
            return null
        }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            respondEmpty(ex, 400)
            null
        }
    }

    private fun serveAttach(ex: HttpExchange, method: String, originHeader: String?) {
        if (method != "POST") return respondEmpty(ex, 405)
        if (originHeader != null) return respondEmpty(ex, 403)
        val tokens = ex.requestHeaders["X-Rtlume-Token"]
        if (tokens == null || tokens.size != 1) return respondEmpty(ex, 403)
        val query = ex.requestURI.rawQuery
        if (query == null || !PORT_QUERY.matches(query)) return respondEmpty(ex, 400)
        val port = query.removePrefix("port=").toInt()
        if (port !in 1..65535) return respondEmpty(ex, 400)
        val answer = when (attach.attach(tokens[0], port)) {
            AttachRegistry.Result.UNKNOWN_TOKEN -> return respondEmpty(ex, 403)
            AttachRegistry.Result.EMBEDDED -> "embedded"
            AttachRegistry.Result.EXTERNAL -> "external"
        }
        respondBody(ex, "text/plain; charset=utf-8", answer)
    }

    private fun respondJson(ex: HttpExchange, json: String) = respondBody(ex, "application/json", json)

    private fun respondBody(ex: HttpExchange, type: String, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        commonHeaders(ex)
        ex.responseHeaders.set("Content-Type", type)
        watchdog.io {
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { writeChunked(it, bytes) }
        }
    }

    /** Writes [bytes] in blocks of at most [COPY_BUFFER]; every block counts as watchdog progress. */
    private fun writeChunked(out: OutputStream, bytes: ByteArray) {
        var off = 0
        while (off < bytes.size) {
            val n = minOf(COPY_BUFFER, bytes.size - off)
            out.write(bytes, off, n)
            off += n
            watchdog.progress()
        }
    }

    private enum class Kind { INDEX, SW, STATIC, NOT_FOUND }

    private class Resolved(val kind: Kind, val file: Path? = null)

    /**
     * Resolves the request to a real file first and decides by file identity, so no spelling of
     * the path (trailing slash, absolute path, case on a case-insensitive file system) can reach
     * the raw `index.html` or `sw.js`.
     */
    private fun serveSurfer(ex: HttpExchange, rawRel: String, head: Boolean) {
        val root = distRoot() ?: return respondEmpty(ex, 404)
        val rel = if (rawRel.isEmpty()) {
            "index.html"
        } else {
            val segments = rawRel.split("/").map { decode(it) ?: return respondEmpty(ex, 404) }
            if (segments.any {
                    it.isEmpty() || it.contains('/') || it.contains('\\') || it.contains('\u0000') || it == "." || it == ".."
                }
            ) {
                return respondEmpty(ex, 404)
            }
            segments.joinToString("/")
        }
        val resolved = try {
            resolveInDist(root, rel)
        } catch (e: IOException) {
            Resolved(Kind.NOT_FOUND)
        } catch (e: InvalidPathException) {
            Resolved(Kind.NOT_FOUND)
        }
        val file = resolved.file
        when {
            file == null || resolved.kind == Kind.NOT_FOUND || resolved.kind == Kind.SW -> respondEmpty(ex, 404)
            resolved.kind == Kind.INDEX -> serveIndex(ex, file, head)
            else -> sendFile(ex, file, contentType(file.fileName.toString()), head)
        }
    }

    private fun resolveInDist(root: Path, rel: String): Resolved {
        val realRoot = root.toRealPath()
        val file = realRoot.resolve(rel).toRealPath()
        if (!file.startsWith(realRoot) || !Files.isRegularFile(file)) return Resolved(Kind.NOT_FOUND)
        val index = realRoot.resolve("index.html")
        if (Files.exists(index) && Files.isSameFile(file, index)) return Resolved(Kind.INDEX, file)
        val sw = realRoot.resolve("sw.js")
        if (Files.exists(sw) && Files.isSameFile(file, sw)) return Resolved(Kind.SW, file)
        return Resolved(Kind.STATIC, file)
    }

    private fun serveIndex(ex: HttpExchange, index: Path, head: Boolean) {
        val raw = try {
            Files.readAllBytes(index)
        } catch (e: IOException) {
            return respondEmpty(ex, 404)
        }
        val html = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw)).toString()
        } catch (e: CharacterCodingException) {
            LOG.warn("Refusing to serve Surfer index.html: not valid UTF-8")
            return respondEmpty(ex, 500)
        }
        val result = SurferIndexRewriter.rewriteChecked(html, hookJs())
        if (result is SurferIndexRewriter.Result.Failed) {
            LOG.warn("Refusing to serve Surfer index.html: ${result.reason}")
            return respondEmpty(ex, 500)
        }
        val bytes = (result as SurferIndexRewriter.Result.Ok).html.toByteArray(Charsets.UTF_8)
        commonHeaders(ex)
        ex.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
        ex.responseHeaders.set("Content-Security-Policy", SurferIndexRewriter.CSP)
        if (head) {
            ex.responseHeaders.set("Content-Length", bytes.size.toString())
            watchdog.io { ex.sendResponseHeaders(200, -1) }
        } else {
            watchdog.io {
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { writeChunked(it, bytes) }
            }
        }
    }

    private fun serveWave(ex: HttpExchange, rawRest: String, head: Boolean) {
        val parts = rawRest.split("/")
        if (parts.size != 2) return respondEmpty(ex, 404)
        val token = parts[0]
        if (!WaveFileRegistry.isTokenShape(token)) return respondEmpty(ex, 404)
        val raw = registry.rawPath(token) ?: return respondEmpty(ex, 404)
        val basename = decode(parts[1]) ?: return respondEmpty(ex, 404)
        // Same function as WaveUrlMapper.urlFor, on the registered string (not via Path).
        if (basename != WaveFileRegistry.baseNameOf(raw)) return respondEmpty(ex, 404)
        val path = registry.resolve(token) ?: return respondEmpty(ex, 404)
        if (!Files.isRegularFile(path)) return respondEmpty(ex, 404)
        sendFile(ex, path, "application/octet-stream", head)
    }

    private fun sendFile(ex: HttpExchange, file: Path, type: String, head: Boolean) {
        val size = try {
            Files.size(file)
        } catch (e: IOException) {
            return respondEmpty(ex, 404)
        }
        val input = try {
            Files.newInputStream(file)
        } catch (e: IOException) {
            return respondEmpty(ex, 404)
        }
        input.use {
            commonHeaders(ex)
            ex.responseHeaders.set("Content-Type", type)
            if (head) {
                ex.responseHeaders.set("Content-Length", size.toString())
                watchdog.io { ex.sendResponseHeaders(200, -1) }
            } else {
                watchdog.io {
                    ex.sendResponseHeaders(200, if (size == 0L) -1 else size)
                    if (size > 0) {
                        ex.responseBody.use { body ->
                            // A file that shrinks ends the connection early (an IOException, logged at debug).
                            copyExactly(it, body, size, watchdog::progress)
                        }
                    }
                }
            }
        }
    }

    private fun commonHeaders(ex: HttpExchange) {
        val h = ex.responseHeaders
        h.set("Cross-Origin-Opener-Policy", "same-origin")
        h.set("Cross-Origin-Embedder-Policy", "require-corp")
        h.set("Cross-Origin-Resource-Policy", "same-origin")
        h.set("Cache-Control", "no-store")
        h.set("X-Content-Type-Options", "nosniff")
    }

    private fun respondEmpty(ex: HttpExchange, code: Int) {
        commonHeaders(ex)
        watchdog.io { ex.sendResponseHeaders(code, -1) }
    }

    /** Percent-decodes one path segment ('+' stays '+'). Null when malformed. */
    private fun decode(segment: String): String? = try {
        URLDecoder.decode(segment.replace("+", "%2B"), Charsets.UTF_8)
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun contentType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "js" -> "text/javascript"
        "wasm" -> "application/wasm"
        "json" -> "application/json"
        "html" -> "text/html; charset=utf-8"
        "css" -> "text/css"
        "ico" -> "image/x-icon"
        "png" -> "image/png"
        "svg" -> "image/svg+xml"
        else -> "application/octet-stream"
    }

    companion object {
        private val LOG = Logger.getInstance(SurferHttpServer::class.java)
        const val THREAD_PREFIX = "RTLume Surfer HTTP"
        private const val HEAD_LABEL = "(request head)"
        // Each channel can hold one blocked poll; keep 8 threads for all other requests.
        private const val MAX_THREADS = ViewerChannelRegistry.MAX_CHANNELS + 8
        internal const val MAX_UP_BYTES = 1_048_576
        internal const val MAX_LOG_BYTES = 4096
        private val POLL_QUERY = Regex("after=[0-9]{1,18}")
        private val PORT_QUERY = Regex("port=[0-9]{1,5}")
        internal const val COPY_BUFFER = 64 * 1024
        internal const val STALL_TIMEOUT_MILLIS = 30_000L

        /**
         * Copies at most [size] bytes: exactly the announced size even when the source grows.
         * A shorter source stops early. [onProgress] runs after every write. Returns the number of bytes written.
         */
        internal fun copyExactly(input: InputStream, out: OutputStream, size: Long, onProgress: () -> Unit = {}): Long {
            val buf = ByteArray(COPY_BUFFER)
            var left = size
            while (left > 0) {
                val n = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                if (n < 0) break
                out.write(buf, 0, n)
                onProgress()
                left -= n
            }
            return size - left
        }
    }
}
