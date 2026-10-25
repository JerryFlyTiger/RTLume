package dev.rtlume.project.generator

/**
 * Renders a [GeneratedFilelist] as a slang-dialect `.f` (PLAN.md §4 M18 G1).
 * `-I`/`-D` and their argument are separate tokens (a `+incdir+` form would be
 * split on '+'); arguments needing protection are single-quoted, because slang
 * expands `$VAR` inside double quotes but not inside single quotes
 * (`CommandLine.cpp:302-330`). Known limit: slang globs the tokenized value
 * (`*`, `?`, `...`), which quoting cannot prevent.
 */
object FilelistRenderer {
    fun render(list: GeneratedFilelist, header: List<String>): String {
        val sb = StringBuilder()
        for (h in header) sb.append("# ").append(h.replace('\n', ' ').replace('\r', ' ')).append('\n')
        for (p in list.incdirs) {
            // slang splits `-I` values on ',' (CommandLineFlags::CommaList, Driver.cpp:180) and
            // quoting does not stop it; `-D` is not split, so only incdirs are refused.
            if (',' in p.toString()) throw GeneratedFilelistException("include directory contains ',', which slang splits on: '$p'")
            sb.append("-I ").append(quote(p.toString())).append('\n')
        }
        for ((name, value) in list.defines) {
            sb.append("-D ").append(quote(if (value == null) name else "$name=$value")).append('\n')
        }
        for (p in list.sources) sb.append(quote(p.toString())).append('\n')
        return sb.toString()
    }

    private fun quote(arg: String): String {
        if (arg.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            throw GeneratedFilelistException("argument cannot be written to a .f file (newline or NUL): '${arg.replace("\n", "\\n").replace("\r", "\\r").replace("\u0000", "\\0")}'")
        }
        val needs = arg.isEmpty() ||
            arg.any { it.isWhitespace() || it in "#'\"\\$" } ||
            arg.contains("//") || arg.contains("/*")
        return if (needs) "'" + arg.replace("'", "'\\''") + "'" else arg
    }
}
