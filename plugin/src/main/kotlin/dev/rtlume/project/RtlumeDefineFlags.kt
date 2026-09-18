package dev.rtlume.project

/** A `` `define ``-style macro name: matches what slang-server's `-D` flag itself accepts. */
private val DEFINE_NAME_REGEX = Regex("[A-Za-z_][A-Za-z0-9_]*")

/** `NAME` -> `NAME` to `null`, `NAME=VALUE` -> `NAME` to `VALUE`. */
private fun splitDefine(entry: String): Pair<String, String?> {
    val eq = entry.indexOf('=')
    return if (eq < 0) entry to null else entry.substring(0, eq) to entry.substring(eq + 1)
}

/**
 * PLAN.md §4 M3a spec 3: `NAME` must be a valid identifier, `VALUE` (if
 * present) must not contain whitespace.
 */
fun isValidDefine(entry: String): Boolean {
    val (name, value) = splitDefine(entry)
    if (!DEFINE_NAME_REGEX.matches(name)) return false
    return value == null || value.none { it.isWhitespace() }
}

/** `NAME` -> `-DNAME`, `NAME=VALUE` -> `-DNAME=VALUE` (PLAN.md §4 M3a spec 3). */
fun defineToFlagToken(entry: String): String = "-D$entry"

/**
 * Rewrites a `.slang/local/server.json` `flags` string (PLAN.md §4 M3a spec
 * 3): removes exactly the tokens this plugin itself wrote last time
 * ([previouslyWritten], each removed once, exact match - hand-written flags
 * that merely look similar are left alone), then appends the current
 * [defines] converted to `-D` tokens.
 *
 * `flags` is a single whitespace-separated string, not a JSON array
 * (confirmed against slang-server v0.3.0 `include/Config.h:34` and its
 * `addDefine` command, `src/SlangServer.cpp:783-816`, which appends to it
 * the same way).
 *
 * Pure so it can be unit-tested without touching the filesystem; the actual
 * VFS write is [RtlumePersonalDefinesWriter].
 */
fun rewriteDefineFlags(existingFlags: String, previouslyWritten: List<String>, defines: List<String>): String {
    val tokens = existingFlags.split(Regex("\\s+")).filterTo(mutableListOf()) { it.isNotEmpty() }
    for (written in previouslyWritten) {
        val index = tokens.indexOf(written)
        if (index >= 0) tokens.removeAt(index)
    }
    tokens += defines.map(::defineToFlagToken)
    return tokens.joinToString(" ")
}
