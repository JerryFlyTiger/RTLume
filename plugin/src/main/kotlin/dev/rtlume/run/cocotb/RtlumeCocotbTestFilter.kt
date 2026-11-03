package dev.rtlume.run.cocotb

/**
 * Rules for the `COCOTB_TEST_FILTER` value (PLAN.md M22).
 *
 * cocotb's `Makefile.inc` (line 156) embeds the filter *unquoted* into a bash recipe line.
 * 2026-10-31 measured with cocotb 2.1.0 + iverilog:
 * - `^test_dff\.passes$` works (runs exactly 1 test), but only because no other test name starts with
 *   it. The `$` is not a real anchor: make expands a lone trailing `$` in a command-line or
 *   environment variable to an empty string, so it has to go through [makeArgument], which writes
 *   `$$`. (bash alone treats a trailing `$` in an assignment as a literal, make is what eats it.)
 * - 2026-11-01 measured: `* ? [ ] { }` in the assignment position are not glob or brace expanded;
 *   `~` at the start of the value expands to `$HOME`.
 * - a filter containing `(`, `|`, a space or a single quote is a bash syntax error, make exits 2.
 * - clearing it with a command-line `COCOTB_TEST_FILTER=` while the regex sits in the environment
 *   drops the filter, so every test runs.
 * So only characters that are safe in an unquoted bash assignment are allowed.
 */
object RtlumeCocotbTestFilter {

    private const val ALLOWED = "_.^*+?[]{},-"

    private fun isAllowedChar(c: Char): Boolean = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in ALLOWED

    /** `$` is only accepted as the very last character (a regex end anchor); anywhere else bash expands it. */
    fun isShellSafe(filter: String): Boolean =
        filter.withIndex().all { (i, c) -> isAllowedChar(c) || (c == '$' && i == filter.lastIndex) }

    private fun isLiteralChar(c: Char): Boolean = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '.'

    /**
     * The filter that runs exactly one test: `^<module>.<name>$`. The `.` is not escaped because a
     * backslash is not shell safe. [module] and [name] may only contain `[A-Za-z0-9_.]`, otherwise
     * (or when either is empty) the result is null. This is stricter than [isShellSafe] because
     * the filter is a regex: a name with a regex metacharacter (`a+b`, `x[1]`) would not match
     * itself, and there is no way to escape it without a backslash.
     */
    fun forSingleTest(module: String, name: String): String? {
        if (module.isEmpty() || name.isEmpty()) return null
        if (!module.all(::isLiteralChar) || !name.all(::isLiteralChar)) return null
        return "^" + module + "." + name + "$"
    }

    /**
     * The make command-line argument that sets the filter. make expands `$` in the value, so each
     * `$` is doubled. B2 always puts this on the make command line, also when [filter] is empty:
     * `COCOTB_TEST_FILTER=` clears a same-named variable left in the IDE environment (the command
     * line value wins over the environment, measured in R4).
     */
    fun makeArgument(filter: String): String = "COCOTB_TEST_FILTER=" + filter.replace("$", "$$")
}
