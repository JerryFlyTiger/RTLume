package dev.rtlume.run.waveform.embedded

import java.io.ByteArrayOutputStream

/**
 * WCP framing (survey-slang-wcp.md section 2): one UTF-8 JSON text followed by
 * a single `\0`. No newline, no length prefix.
 *
 * Pure and single-threaded: bytes in, complete messages out. Bytes are
 * accumulated raw and decoded only once a whole message is present, so a
 * multi-byte UTF-8 character split across chunks is safe.
 *
 * Once a single message exceeds [maxMessageBytes] the decoder enters a failed
 * state ([isFailed]) and never emits again; the caller is expected to close
 * the connection.
 */
class WcpFrameDecoder(private val maxMessageBytes: Int = DEFAULT_MAX_MESSAGE_BYTES) {

    private val pending = ByteArrayOutputStream()

    var isFailed: Boolean = false
        private set

    fun feed(chunk: ByteArray): List<String> = feed(chunk, chunk.size)

    /**
     * Feeds the first [length] bytes of [chunk]; returns every message completed by them, in order.
     *
     * [length] must be in `0..chunk.size`. The caller must handle both the returned list and
     * [isFailed]: messages completed before the oversize one are still returned in the same call
     * that sets [isFailed].
     */
    fun feed(chunk: ByteArray, length: Int): List<String> {
        if (isFailed) return emptyList()
        val out = ArrayList<String>()
        var start = 0
        for (i in 0 until length) {
            if (chunk[i] != 0.toByte()) continue
            if (pending.size() + (i - start) > maxMessageBytes) {
                fail()
                return out
            }
            pending.write(chunk, start, i - start)
            out.add(String(pending.toByteArray(), Charsets.UTF_8))
            pending.reset()
            start = i + 1
        }
        if (pending.size() + (length - start) > maxMessageBytes) {
            fail()
            return out
        }
        pending.write(chunk, start, length - start)
        return out
    }

    private fun fail() {
        isFailed = true
        pending.reset()
    }

    companion object {
        const val DEFAULT_MAX_MESSAGE_BYTES: Int = 16 * 1024 * 1024

        /** [json] as UTF-8 followed by the terminating `\0`. */
        fun encode(json: String): ByteArray {
            val body = json.toByteArray(Charsets.UTF_8)
            return body.copyOf(body.size + 1)
        }
    }
}
