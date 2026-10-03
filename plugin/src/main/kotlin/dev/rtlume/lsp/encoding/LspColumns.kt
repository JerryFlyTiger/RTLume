package dev.rtlume.lsp.encoding

/**
 * Column conversion between UTF-16 code units (IntelliJ / LSP default) and UTF-8 bytes
 * (what slang-server v0.3.0 actually uses). [line] is one line WITHOUT its terminator.
 *
 * Clamping rules: a column past the end of the line becomes the end of the line; a column inside
 * a multi-unit character (mid surrogate pair, mid multi-byte sequence) rounds DOWN to that
 * character's start.
 */
object LspColumns {
    fun isAscii(line: String): Boolean {
        for (c in line) if (c.code >= 0x80) return false
        return true
    }

    fun utf16ToUtf8Col(line: String, col: Int): Int {
        if (col <= 0) return col
        if (isAscii(line)) return minOf(col, line.length)
        var i = 0
        var bytes = 0
        val n = line.length
        while (i < col && i < n) {
            val c = line[i]
            if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(line[i + 1])) {
                if (i + 2 > col) break // column points between the two halves: round down
                bytes += 4
                i += 2
            } else {
                bytes += utf8Size(c)
                i += 1
            }
        }
        return bytes
    }

    fun utf8ToUtf16Col(line: String, byteCol: Int): Int {
        if (byteCol <= 0) return byteCol
        if (isAscii(line)) return minOf(byteCol, line.length)
        var i = 0
        var bytes = 0
        val n = line.length
        while (i < n && bytes < byteCol) {
            val c = line[i]
            val pair = Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(line[i + 1])
            val size = if (pair) 4 else utf8Size(c)
            if (bytes + size > byteCol) break // column inside this character: round down
            bytes += size
            i += if (pair) 2 else 1
        }
        return i
    }

    private fun utf8Size(c: Char): Int = when {
        c.code < 0x80 -> 1
        c.code < 0x800 -> 2
        else -> 3
    }
}
