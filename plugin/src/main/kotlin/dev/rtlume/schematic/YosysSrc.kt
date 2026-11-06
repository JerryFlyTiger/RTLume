package dev.rtlume.schematic

/**
 * A position parsed from a yosys `src` attribute; lines and columns are 1-based. Paths are left as written.
 * [endColumn] is exclusive: `a & b` at column 14 of line 20 is `20.14-20.19`.
 * When the source text gives less than `L.C-L.C`, the missing parts fall back as follows:
 * start column = 1, end line = start line, end column = start column (a zero-width range).
 * Any line or column of 0 (e.g. `top.sv:0.0-0.0`) is not a real position and is rejected.
 */
data class YosysSrcLocation(
    val path: String,
    val startLine: Int,
    val startColumn: Int,
    val endLine: Int,
    val endColumn: Int,
)

object YosysSrc {

    // L, L.C, L.C-L.C (also L-L and L.C-L as tolerant variants)
    private val POSITION = Regex("""(\d+)(?:\.(\d+))?(?:-(\d+)(?:\.(\d+))?)?""")

    /** First parsable `|`-joined segment of [src], or null when none parses. */
    fun parse(src: String): YosysSrcLocation? {
        for (segment in src.split('|')) {
            parseSegment(segment.trim())?.let { return it }
        }
        return null
    }

    private fun parseSegment(segment: String): YosysSrcLocation? {
        // The path may itself contain ':' (drive letters), so split at the last one.
        val colon = segment.lastIndexOf(':')
        if (colon <= 0) return null
        val path = segment.substring(0, colon)
        val m = POSITION.matchEntire(segment.substring(colon + 1)) ?: return null
        val startLine = m.groupValues[1].toIntOrNull() ?: return null
        val startColumn = m.groupValues[2].ifEmpty { "1" }.toIntOrNull() ?: return null
        val endLine = m.groupValues[3].ifEmpty { startLine.toString() }.toIntOrNull() ?: return null
        val endColumn = m.groupValues[4].ifEmpty { startColumn.toString() }.toIntOrNull() ?: return null
        if (startLine < 1 || startColumn < 1 || endLine < 1 || endColumn < 1) return null
        return YosysSrcLocation(path, startLine, startColumn, endLine, endColumn)
    }
}
