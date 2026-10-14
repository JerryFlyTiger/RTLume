package dev.rtlume.lint

import java.nio.charset.Charset

/**
 * One `%Warning-CODE` / `%Error[-CODE]` entry of verilator's stderr
 * (PLAN.md M11 測繪結論, D4/D5).
 *
 * [line] and [column] are 1-based; [column] counts UTF-8 **bytes**, not
 * characters (verilator 5.052). [markerLength] is the length of the `^~~~`
 * marker under the primary location, or null when verilator printed none.
 * [sourceLine] is the text after the `|` of the `N | ...` source line shown under the
 * primary location, or null when verilator printed none. It is verilator's sanitized
 * text, not the document's original line: every byte of a non-ASCII character becomes
 * one space, a tab becomes one space, comments are stripped, and the single separator
 * space after `|` is removed. So equality with the document line cannot be used to
 * decide whether [column] is trustworthy.
 * [path]/[line]/[column] are all null for location-less messages
 * (`%Error: Exiting due to ...`, `Invalid option`, ...).
 */
data class RtlumeVerilatorMessage(
    val isError: Boolean,
    val code: String?,
    val path: String?,
    val line: Int?,
    val column: Int?,
    val markerLength: Int?,
    val text: String,
    val sourceLine: String? = null,
)

/** A UTF-16 range relative to the start of a line. */
data class RtlumeLineSpan(val start: Int, val endExclusive: Int)

object RtlumeVerilatorOutputParser {

    private val HEAD_REGEX = Regex("""^%(Warning|Error)(?:-([A-Za-z0-9_]+))?: (.*)$""")

    /** Path may contain spaces and non-ASCII, hence lazy `.+?` up to the first `:N:N: `. */
    private val LOCATION_REGEX = Regex("""^(.+?):(\d+):(\d+): (.*)$""")

    /** Indented secondary location, e.g. `    /p/m.sv:3:25: ... Location of other driving block`. */
    private val SECONDARY_LOCATION_REGEX = Regex("""^\s++\S.*?:\d+:\d+: .*$""")

    /** Source display line `   12 | text` - [1] is the text after `| ` (or after `|`). */
    private val SOURCE_LINE_REGEX = Regex("""^\s*\d+ \|(?: )?(.*)$""")

    /** `   |   ^~~~~` - [1] is the `~` run. */
    private val MARKER_REGEX = Regex("""^\s*\|\s*\^(~*)""")

    private class Builder(
        val isError: Boolean,
        val code: String?,
        val path: String?,
        val line: Int?,
        val column: Int?,
        val text: String,
    ) {
        var markerLength: Int? = null
        var sourceLine: String? = null

        /** True once a secondary-location line was seen: later markers belong to it, not to us. */
        var inSecondary = false

        /** True for an indented location line equal to ours in path, line and column, with an empty text. */
        fun isPrimaryRepeat(indentedLine: String): Boolean {
            val loc = LOCATION_REGEX.matchEntire(indentedLine.trimStart()) ?: return false
            return loc.groupValues[4].isBlank() &&
                loc.groupValues[1] == path &&
                loc.groupValues[2].toIntOrNull() == line &&
                loc.groupValues[3].toIntOrNull() == column
        }

        fun build() = RtlumeVerilatorMessage(isError, code, path, line, column, markerLength, text, sourceLine)
    }

    /**
     * Never throws: lines that match nothing are skipped. Only the first marker
     * line that belongs to the primary location is used (a marker after a
     * secondary `file:l:c: ... Location of ...` line belongs to that location).
     */
    fun parse(stderr: String): List<RtlumeVerilatorMessage> {
        val result = mutableListOf<RtlumeVerilatorMessage>()
        var current: Builder? = null
        fun flush() {
            current?.let { result += it.build() }
            current = null
        }

        for (line in stderr.lineSequence()) {
            val head = HEAD_REGEX.matchEntire(line)
            if (head != null) {
                flush()
                val isError = head.groupValues[1] == "Error"
                val code = head.groupValues[2].ifEmpty { null }
                val rest = head.groupValues[3]
                val loc = LOCATION_REGEX.matchEntire(rest)
                val lineNo = loc?.groupValues?.get(2)?.toIntOrNull()
                val colNo = loc?.groupValues?.get(3)?.toIntOrNull()
                current = if (loc != null && lineNo != null && colNo != null) {
                    Builder(isError, code, loc.groupValues[1], lineNo, colNo, loc.groupValues[4])
                } else {
                    Builder(isError, code, null, null, null, rest)
                }
                continue
            }
            val b = current ?: continue
            val source = SOURCE_LINE_REGEX.matchEntire(line)
            if (source != null) {
                // a source display line, never a location line even if its content looks like one
                if (!b.inSecondary && b.sourceLine == null) b.sourceLine = source.groupValues[1]
                continue
            }
            if (line.isEmpty() || !line[0].isWhitespace()) {
                // Report banner (`- V e r i l a t i o n ...`) or other unindented text: ends the entry.
                flush()
                continue
            }
            if (SECONDARY_LOCATION_REGEX.matches(line)) {
                // Some warnings (MULTIDRIVEN in always_ff) repeat the primary location with an empty
                // text right before the primary's source line: that is the primary, not a secondary.
                if (!b.isPrimaryRepeat(line)) b.inSecondary = true
                continue
            }
            if (!b.inSecondary && b.markerLength == null) {
                val marker = MARKER_REGEX.find(line)
                if (marker != null) b.markerLength = 1 + marker.groupValues[1].length
            }
        }
        flush()
        return result
    }

    /**
     * D5: converts verilator's byte [column] (UTF-8 unless [charset] says otherwise) (1-based) and [markerLength]
     * (bytes of `^~~~`, null = 1) into a UTF-16 span of [lineText].
     *
     * - A byte boundary inside a multi-byte character widens to the whole character.
     * - An end past the line end is cut to the line end.
     * - A [column] past the line end marks the whole line.
     * - An empty line yields `0..0`. Never throws.
     *
     * [charset] only suits ASCII-compatible, stateless encodings (bytes are counted per
     * code point). BOM-carrying ones such as UTF-16 are miscounted; verilator cannot read them anyway.
     */
    fun toLineSpan(
        lineText: String,
        column: Int,
        markerLength: Int?,
        charset: Charset = Charsets.UTF_8,
    ): RtlumeLineSpan {
        val startByte = (column - 1).coerceAtLeast(0)
        val endByte = startByte.toLong() + (markerLength ?: 1)

        var start = -1
        var end = lineText.length
        var bytePos = 0L
        var i = 0
        while (i < lineText.length) {
            val cp = lineText.codePointAt(i)
            val next = i + Character.charCount(cp)
            val nextByte = bytePos + byteLength(cp, charset)
            if (start < 0 && startByte < nextByte) start = i
            if (start >= 0 && endByte <= nextByte) {
                end = next
                break
            }
            bytePos = nextByte
            i = next
        }
        if (start < 0) return RtlumeLineSpan(0, lineText.length)
        return RtlumeLineSpan(start, end)
    }

    private fun byteLength(codePoint: Int, charset: Charset): Int =
        if (charset == Charsets.UTF_8) utf8Length(codePoint) else String(Character.toChars(codePoint)).toByteArray(charset).size

    private fun utf8Length(codePoint: Int): Int = when {
        codePoint < 0x80 -> 1
        codePoint < 0x800 -> 2
        codePoint < 0x10000 -> 3
        else -> 4
    }
}
