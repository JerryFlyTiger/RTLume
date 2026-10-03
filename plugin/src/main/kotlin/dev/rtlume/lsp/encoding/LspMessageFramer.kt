package dev.rtlume.lsp.encoding

/** A malformed LSP header block (no usable `Content-Length`, or an absurdly long header). */
class LspFramingException(message: String) : RuntimeException(message)

/**
 * Splits an LSP byte stream (`Content-Length: N\r\n\r\n<N bytes>`) into message bodies.
 *
 * Feed arbitrary chunks (half a header, several messages in one chunk); [feed] returns every
 * message body that became complete. Header names are case-insensitive and extra headers such as
 * `Content-Type` are ignored. One instance per stream direction; not thread-safe by itself.
 */
class LspMessageFramer {
    private var buf = ByteArray(4096)
    private var len = 0
    private var expected = -1

    fun feed(data: ByteArray, off: Int = 0, count: Int = data.size - off): List<ByteArray> {
        ensureCapacity(len + count)
        System.arraycopy(data, off, buf, len, count)
        len += count
        val out = ArrayList<ByteArray>()
        while (true) {
            if (expected < 0) {
                val headerEnd = indexOfHeaderEnd()
                if (headerEnd < 0) {
                    if (len > MAX_HEADER_BYTES) throw LspFramingException("LSP header block exceeds $MAX_HEADER_BYTES bytes")
                    break
                }
                expected = parseContentLength(String(buf, 0, headerEnd, Charsets.ISO_8859_1))
                consume(headerEnd + 4)
            }
            if (len < expected) break
            out.add(buf.copyOfRange(0, expected))
            consume(expected)
            expected = -1
        }
        return out
    }

    private fun indexOfHeaderEnd(): Int {
        for (i in 0..len - 4) {
            if (buf[i] == CR && buf[i + 1] == LF && buf[i + 2] == CR && buf[i + 3] == LF) return i
        }
        return -1
    }

    private fun parseContentLength(header: String): Int {
        for (line in header.split("\r\n")) {
            val colon = line.indexOf(':')
            if (colon < 0) continue
            if (line.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) {
                val n = line.substring(colon + 1).trim().toIntOrNull()
                if (n == null || n < 0) throw LspFramingException("bad Content-Length: '$line'")
                return n
            }
        }
        throw LspFramingException("LSP header block without Content-Length")
    }

    private fun consume(n: Int) {
        System.arraycopy(buf, n, buf, 0, len - n)
        len -= n
    }

    private fun ensureCapacity(needed: Int) {
        if (needed > buf.size) buf = buf.copyOf(maxOf(needed, buf.size * 2))
    }

    companion object {
        private const val CR = '\r'.code.toByte()
        private const val LF = '\n'.code.toByte()
        private const val MAX_HEADER_BYTES = 64 * 1024

        /** Wraps [body] into `Content-Length: <byte count>\r\n\r\n` + body. */
        fun frame(body: ByteArray): ByteArray {
            val header = "Content-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
            return header + body
        }
    }
}
