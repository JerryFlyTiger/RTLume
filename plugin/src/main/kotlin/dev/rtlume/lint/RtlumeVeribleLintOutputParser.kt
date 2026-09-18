package dev.rtlume.lint

/**
 * One verible-verilog-lint rule violation (PLAN.md §4 M3c spec 2). Syntax
 * errors (no `[rule]` suffix) never become one of these -
 * [RtlumeVeribleLintOutputParser.parse] drops those lines entirely.
 */
data class RtlumeLintViolation(
    /** 1-based. */
    val line: Int,
    /** 1-based. */
    val col: Int,
    /**
     * 1-based, **inclusive** end column - empirically verified against the
     * local `verible-verilog-lint` binary (`v0.0-4126-g2b611e4d`): a
     * 128-character line that overflows the 100-column limit is reported as
     * `101-128`, where 128 is that line's exact length (not 129, which an
     * exclusive end would need to cover the last character). Null when the
     * tool reported no range at all; the caller marks a single character.
     */
    val colEnd: Int?,
    /** verible's message text, without the trailing `[Style: ...] [rule]` suffix. */
    val message: String,
    val rule: String,
)

/**
 * Parses verible-verilog-lint's line-oriented output (PLAN.md §4 M3c spec
 * 2). Violations are reported on stderr, syntax errors on stdout (PLAN.md §4
 * M3 開工前偵察) - both streams are parsed by [parse], but only lines with a
 * `[rule]` suffix become a [RtlumeLintViolation]; a syntax error line has no
 * such suffix and is silently dropped (M3c spec 2: "語法錯誤不標，slang-server
 * 已經報了").
 */
object RtlumeVeribleLintOutputParser {

    // PLAN.md §4 M3c spec 2's exact regex.
    private val LINE_REGEX = Regex("""^(.*?):(\d+):(\d+)(?:-(\d+))?: (.*?)(?: \[Style: ([^\]]+)\] \[([^\]]+)\])?$""")

    fun parse(stdout: String, stderr: String): List<RtlumeLintViolation> =
        (stdout.lineSequence() + stderr.lineSequence()).mapNotNull { parseLine(it) }.toList()

    internal fun parseLine(line: String): RtlumeLintViolation? {
        val match = LINE_REGEX.find(line) ?: return null
        val rule = match.groupValues[7]
        // Group 7 only participates when the whole "[Style: ...] [rule]" suffix
        // matched - absent on a syntax-error line, which must not be annotated.
        if (rule.isEmpty()) return null

        val lineNum = match.groupValues[2].toIntOrNull() ?: return null
        val col = match.groupValues[3].toIntOrNull() ?: return null
        val colEnd = match.groupValues[4].toIntOrNull()
        val message = match.groupValues[5]

        return RtlumeLintViolation(lineNum, col, colEnd, message, rule)
    }
}
