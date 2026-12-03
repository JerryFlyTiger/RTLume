package dev.rtlume.run.waveform

import dev.rtlume.exec.RtlumeExecutablePathResolver
import java.io.File
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Whether the viewer named by an effective `wcpCommand` (PLAN.md §4 M5c
 * spec 1: [RtlumeWcpCommandResolver]) can actually be started (spec 2:
 * "第一個 token 解析得到"). `slang.openWaveform` must never be sent unless
 * this returns `true` - sending it when the viewer can't start hangs
 * slang-server forever (PLAN.md §4 M5 開工前偵察: `fork()+execvp()` then an
 * unbounded `accept()` on the single worker thread that also serves every
 * other request).
 *
 * Exception (M32 C2): when this slang-server start went through the embedded
 * viewer (bridge state is not `NONE`) and the embedded verdict is `ELIGIBLE`,
 * [RtlumeWaveformOpener] sends without consulting this, because the shim or
 * the existing link takes over.
 */
object RtlumeWaveformViewer {

    /** @param projectRoot slang-server's own cwd (PLAN.md §4 M5c 第 1 輪冷讀 item 7), used to resolve a first token that contains a `/` but isn't absolute. */
    fun isAvailable(wcpCommand: String, projectRoot: Path?): Boolean =
        bracesAreConservativelyValid(wcpCommand) && resolve(wcpCommand, projectRoot) != null

    /**
     * PLAN.md §4 M5c 第 2 輪冷讀 item 1: slang-server substitutes the port into
     * `wcpCommand` by running it through `fmt::format` (`~/Developer/slang-server`
     * `src/ast/WcpClient.cpp:35,82-90`) *before* tokenizing, in a forked child
     * with no try/catch around the call. Any brace shape other than a bare
     * `{}` - unpaired `{`/`}`, `{{`, an indexed/formatted argument like `{0}`
     * or `{:x}` - throws `fmt::format_error` and kills the child before
     * `execvp` ever runs, hanging the parent's `accept()` forever; a command
     * with *no* `{}` at all leaves the viewer with no port to connect back
     * on, also hanging forever. A *second* bare `{}` is unsafe too: the call
     * only ever passes one format argument (the port), so two placeholders
     * throw `fmt::format_error` for "not enough arguments" just like any
     * other malformed shape (PLAN.md §4 M5c 第 3 輪冷讀 item 1). This is
     * deliberately conservative: it requires *exactly one* bare `{}` and
     * rejects every other brace shape - correctness here means never letting
     * an unsafe command through, not accepting everything `fmt::format`
     * would.
     */
    fun bracesAreConservativelyValid(command: String): Boolean {
        val bareBraceCount = Regex("\\{\\}").findAll(command).count()
        if (bareBraceCount != 1) return false
        val withoutBareBraces = command.replace("{}", "")
        return !withoutBareBraces.contains('{') && !withoutBareBraces.contains('}')
    }

    /**
     * ASCII-only leading whitespace, matching `std::stringstream >> token`'s
     * own notion of whitespace (`std::isspace` in the "C" locale: space,
     * `\t`, `\n`, `\v`, `\f`, `\r`) - unlike [String.trim], which also strips
     * Unicode whitespace (e.g. U+00A0 NBSP) that the server would instead
     * treat as an ordinary, non-skipped character and fold into the token
     * itself (PLAN.md §4 M5c 第 2 輪冷讀 item 5).
     */
    private val asciiWhitespace = charArrayOf(' ', '\t', '\n', '\u000B', '\u000C', '\r')

    /**
     * Splits off the first whitespace-separated token of [command]. Matches
     * slang-server's own tokenizing exactly (`std::stringstream >> token`,
     * `~/Developer/slang-server` `src/ast/WcpClient.cpp:82-90`): plain
     * whitespace splitting, not shell-word splitting - a quote character is
     * just another literal character, not a delimiter escape. Returns `null`
     * for a blank command.
     */
    fun firstToken(command: String): String? {
        val trimmed = command.trimStart(*asciiWhitespace)
        if (trimmed.isEmpty()) return null
        return trimmed.split(Regex("\\s+"), limit = 2)[0]
    }

    /**
     * Resolves [wcpCommand]'s first token to an executable path, or `null`
     * if it can't be found.
     *
     * `execvp` semantics decide how the token is interpreted (PLAN.md §4 M5c
     * 第 1 輪冷讀 item 7: "第一個 token 含 `/` 但不是絕對路徑時,`execvp` 不查
     * PATH、直接相對 server cwd"):
     *  - an absolute token must exist and be executable at that exact path.
     *  - a token containing a `/` anywhere (but not absolute) is resolved
     *    against [projectRoot] (slang-server's cwd), never PATH - matching
     *    `execvp`'s own rule that any slash in the filename skips the `PATH`
     *    search entirely.
     *  - a bare name (no `/` at all, e.g. `surfer`) is looked up on PATH via
     *    [RtlumeExecutablePathResolver] - the same resolver `RtlumeSettings`'
     *    other executable paths use, so a viewer found this way behaves the
     *    same as `iverilog`/`vvp`/`slang-server` (login-shell PATH on macOS,
     *    `PathEnvironmentVariableUtil.findExecutableInPathOnAnyOS`).
     */
    internal fun resolve(wcpCommand: String, projectRoot: Path?): String? {
        val token = firstToken(wcpCommand) ?: return null
        val configuredPath = when {
            File(token).isAbsolute -> token
            token.contains('/') -> resolveAgainstProjectRoot(token, projectRoot) ?: return null
            else -> ""
        }
        return when (val resolution = RtlumeExecutablePathResolver.resolve(token, configuredPath)) {
            is RtlumeExecutablePathResolver.Resolution.Found -> resolution.path
            is RtlumeExecutablePathResolver.Resolution.NotFound -> null
        }
    }

    /**
     * PLAN.md §4 M5c 第 2 輪冷讀 item 3: a token with a path character
     * `Path.resolve` itself rejects (e.g. an embedded NUL from a JSON
     * `"\u0000"` escape) throws [InvalidPathException], not something either
     * [firstToken] or [RtlumeExecutablePathResolver] would ever produce or
     * expect - unhandled here, it used to propagate out of [isAvailable]
     * entirely and be swallowed by [RtlumeWaveformOpener.openWaveform]'s
     * outer log-only catch, skipping both the fallback and the notification.
     * Treated the same as "the token can't be resolved to an executable":
     * `null`.
     */
    private fun resolveAgainstProjectRoot(token: String, projectRoot: Path?): String? =
        try {
            projectRoot?.resolve(token)?.toString()
        } catch (e: InvalidPathException) {
            null
        }
}
