package dev.rtlume.schematic

/**
 * Types shared by the schematic and FSM dot generators (PLAN.md M23 D3).
 * Both generators are pure Kotlin: colours come in as `#rrggbb` strings so
 * the caller decides the theme (JBColor lives in the UI layer).
 */
data class DotPalette(
    val background: String,
    val foreground: String,
    val edge: String,
    val nodeFill: String,
    val nodeBorder: String,
    val portFill: String,
    val constFill: String,
    val accent: String,
) {
    companion object {
        val LIGHT = DotPalette(
            background = "#ffffff",
            foreground = "#1f1f1f",
            edge = "#4a4a4a",
            nodeFill = "#f2f4f7",
            nodeBorder = "#6b7280",
            portFill = "#e0ecff",
            constFill = "#fff4d6",
            accent = "#1f6feb",
        )
        val DARK = DotPalette(
            background = "#1e1f22",
            foreground = "#dfe1e5",
            edge = "#a8adb5",
            nodeFill = "#2b2d30",
            nodeBorder = "#8c9099",
            portFill = "#1f3a5f",
            constFill = "#4a3d1a",
            accent = "#58a6ff",
        )
    }
}

/** What kind of object a dot node draws. */
enum class DotNodeKind {
    /** A port of the drawn module. */
    PORT,

    /** A yosys internal cell (`$and`, `$dff`, ...). */
    CELL,

    /** An instance of a user module (including `$paramod...`). */
    INSTANCE,

    /** A constant driver. */
    CONST,

    /** A state of an FSM diagram. */
    STATE,
}

/**
 * What a dot node stands for. [id] is the dot node name (a generated safe
 * identifier such as `n3`, never a yosys name); [name] is the yosys object
 * name as it appears in `write_json`; [src] is the raw yosys `src` attribute
 * (`file:L.C-L.C`, possibly several joined by `|`) or null. [type] is the
 * yosys cell type for [DotNodeKind.CELL] and [DotNodeKind.INSTANCE] nodes
 * (`$and`, `leaf`, `$paramod\leaf\W=8`), otherwise null.
 *
 * The viewer takes node identity, name and source from this table, never
 * from the `rtl_*` attributes read back through `dot -Tjson` (see [DotText.quoted]).
 */
data class DotNodeInfo(
    val id: String,
    val name: String,
    val src: String?,
    val kind: DotNodeKind = DotNodeKind.CELL,
    val type: String? = null,
)

/** Generated dot text plus the node table the viewer uses for hit-testing and navigation. */
data class DotGraph(
    val text: String,
    val nodes: Map<String, DotNodeInfo>,
)

object DotText {

    /**
     * A dot double-quoted string: backslash and double quote escaped, newlines become `\n`,
     * carriage returns dropped.
     *
     * `dot -Tjson` returns the dot string unrestored for all attributes, `label` included:
     * backslashes stay doubled and a newline comes back as the two literal characters `\n`.
     * Only the rendered SVG text is restored. The viewer (slice D) always takes names and
     * sources from [DotGraph.nodes], never from `label` or `rtl_*` read back through `-Tjson`.
     */
    fun quoted(value: String): String {
        val sb = StringBuilder(value.length + 2).append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> {}
                else -> sb.append(ch)
            }
        }
        return sb.append('"').toString()
    }

    /**
     * One field of a `shape=record` label, already escaped for the inside of
     * a dot quoted string: backslash, double quote, the record metacharacters
     * `{ } | < >` and space are backslash-escaped; newlines become `\n`.
     * Join fields with `|`, `{`, `}` as needed and wrap with [quotedRaw] -
     * never with [quoted], which would escape the backslashes a second time.
     */
    fun recordField(value: String): String {
        val sb = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                '\\', '"', '{', '}', '|', '<', '>', ' ' -> sb.append('\\').append(ch)
                '\n' -> sb.append("\\n")
                '\r' -> {}
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /** Wraps text that is already escaped (see [recordField]) in double quotes. */
    fun quotedRaw(escaped: String): String = "\"" + escaped + "\""
}
