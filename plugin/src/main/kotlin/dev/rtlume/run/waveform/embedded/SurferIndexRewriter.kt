package dev.rtlume.run.waveform.embedded

/**
 * Pure rewrite of Surfer's `index.html` (architect.md section 8, layer 1): drops goatcounter,
 * drops the service worker registration, injects the hook. Every step is checked, so a changed
 * Surfer version is refused instead of being served half-rewritten.
 */
object SurferIndexRewriter {

    const val HOOK_MARKER = "/*SURFER_SETUP_HOOKS*/"

    /** Sent only with `index.html` (architect.md section 8, layer 2). */
    const val CSP = "default-src 'none'; script-src 'self' 'unsafe-inline' 'wasm-unsafe-eval'; " +
        "style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self' data:; " +
        "connect-src 'self'; worker-src 'none'; manifest-src 'self'; base-uri 'self'; " +
        "form-action 'none'; frame-ancestors 'none'"

    sealed class Result {
        data class Ok(val html: String) : Result()
        data class Failed(val reason: String) : Result()
    }

    private val SCRIPT_BLOCK = Regex("<script\\b[^>]*>.*?</script>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    fun rewriteChecked(html: String, hookJs: String): Result {
        val markerCount = Regex.escape(HOOK_MARKER).toRegex().findAll(html).count()
        if (markerCount != 1) return Result.Failed("hook marker appears $markerCount times, expected 1")

        var goatcounter = 0
        var serviceWorker = 0
        val stripped = SCRIPT_BLOCK.replace(html) { m ->
            val block = m.value
            when {
                block.contains("goatcounter", ignoreCase = true) || block.contains("gc.zgo.at") -> {
                    goatcounter++
                    ""
                }
                block.contains("serviceWorker.register") -> {
                    serviceWorker++
                    ""
                }
                else -> block
            }
        }
        if (goatcounter == 0) return Result.Failed("no goatcounter script found")
        if (serviceWorker == 0) return Result.Failed("no service worker registration script found")

        // The marker must have survived the stripping (it may have lived inside a removed block).
        val markersLeft = stripped.split(HOOK_MARKER).size - 1
        if (markersLeft != 1) return Result.Failed("hook marker appears $markersLeft times after stripping, expected 1")
        // The hook sits inside a module script: it must not be able to end that script early.
        if (hookJs.contains("</script", ignoreCase = true)) return Result.Failed("hook contains '</script'")
        // '<!--' followed by '<script' puts the parser in the double-escaped state, where '</script>' no longer ends the script.
        if (hookJs.contains("<!--")) return Result.Failed("hook contains '<!--'")

        // Plain string replace: '$' and '\' in hookJs have no special meaning.
        val result = stripped.replace(HOOK_MARKER, hookJs)
        if (!result.contains(hookJs)) return Result.Failed("hook missing from the result")
        // The two analytics names are matched case-insensitively; serviceWorker.register is a JS identifier.
        for (forbidden in listOf("goatcounter", "gc.zgo.at")) {
            if (result.contains(forbidden, ignoreCase = true)) return Result.Failed("result still contains '$forbidden'")
        }
        if (result.contains("serviceWorker.register")) return Result.Failed("result still contains 'serviceWorker.register'")
        return Result.Ok(result)
    }

    /** The rewritten HTML, or null when any check fails. Use [rewriteChecked] for the reason. */
    fun rewrite(html: String, hookJs: String): String? = (rewriteChecked(html, hookJs) as? Result.Ok)?.html
}
