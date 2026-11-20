package dev.rtlume.run.waveform.embedded

import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

/**
 * Plays the viewer page and the shim against a real [RtlumeSurferHttpServer], over raw sockets.
 * Every request has connect and read deadlines. POSTs carry `Origin`; attach does not.
 */
class FakeViewerPage(private val origin: String) {

    class Response(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
        val text: String get() = String(body, Charsets.UTF_8)
    }

    data class PollResult(val status: Int, val next: Long, val messages: List<String>)

    private val uri = URI(origin)
    private val port = uri.port

    /** `POST <attachUrl>?port=P` with the token header and no Origin. Returns the status and body. */
    fun attach(attachUrl: String, token: String, port: Int): Pair<Int, String> {
        val path = URI(attachUrl).rawPath
        val r = raw("POST", "$path?port=$port", listOf("X-Rtlume-Token: $token"), ByteArray(0))
        return r.status to r.text
    }

    /** Returns `after`. */
    fun ready(vt: String): Long {
        val r = post("/v/$vt/ready", null)
        check(r.status == 200) { "ready answered ${r.status}" }
        return JsonParser.parseString(r.text).asJsonObject.get("after").asLong
    }

    fun up(vt: String, json: String): Int = post("/v/$vt/up", json.toByteArray(Charsets.UTF_8)).status

    fun log(vt: String, text: String): Int = post("/v/$vt/log", text.toByteArray(Charsets.UTF_8)).status

    /** One long poll. The server holds it up to its poll timeout (20 s by default), so call it only when a message is expected. */
    fun poll(vt: String, after: Long): PollResult {
        val r = raw("GET", "/v/$vt/poll?after=$after", emptyList(), null, readTimeoutMillis = 30_000)
        if (r.status != 200) return PollResult(r.status, after, emptyList())
        val obj = JsonParser.parseString(r.text).asJsonObject
        return PollResult(200, obj.get("next").asLong, obj.getAsJsonArray("messages").map { it.asString })
    }

    /** Polls until [count] messages arrived or [deadlineMillis] passed. Returns what was collected, in order, and the last `next`. */
    fun collect(vt: String, after: Long, count: Int, deadlineMillis: Long = 10_000): Pair<List<String>, Long> {
        val deadline = System.nanoTime() + deadlineMillis * 1_000_000
        val out = ArrayList<String>()
        var next = after
        while (out.size < count && System.nanoTime() < deadline) {
            val r = poll(vt, next)
            if (r.status != 200) break
            out.addAll(r.messages)
            next = r.next
        }
        return out to next
    }

    fun get(url: String): Pair<Int, ByteArray> {
        val u = URI(url)
        val target = u.rawPath + (u.rawQuery?.let { "?$it" } ?: "")
        val r = raw("GET", target, emptyList(), null)
        return r.status to r.body
    }

    private fun post(target: String, body: ByteArray?): Response =
        raw("POST", target, listOf("Origin: $origin"), body ?: ByteArray(0))

    private fun raw(
        method: String,
        target: String,
        extra: List<String>,
        body: ByteArray?,
        readTimeoutMillis: Int = 10_000,
    ): Response {
        Socket().use { s ->
            s.soTimeout = readTimeoutMillis
            s.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 10_000)
            val sb = StringBuilder("$method $target HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n")
            extra.forEach { sb.append(it).append("\r\n") }
            if (body != null) sb.append("Content-Length: ${body.size}\r\n")
            sb.append("Connection: close\r\n\r\n")
            val out = s.getOutputStream()
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            if (body != null && body.isNotEmpty()) out.write(body)
            out.flush()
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
            check(split >= 0) { "no header terminator (got ${all.size} bytes)" }
            val lines = String(all, 0, split, Charsets.ISO_8859_1).split("\r\n")
            val status = lines[0].split(" ")[1].toInt()
            val headers = HashMap<String, String>()
            for (l in lines.drop(1)) headers[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim()
            return Response(status, headers, all.copyOfRange(split + 4, all.size))
        }
    }
}
