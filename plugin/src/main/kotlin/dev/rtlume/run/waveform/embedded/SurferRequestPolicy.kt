package dev.rtlume.run.waveform.embedded

/**
 * Request policy for the embedded Surfer page: pure string functions, no JCEF/CEF types, so they
 * run (and are tested) in IDEs without JCEF.
 *
 * Comparison is case sensitive: CEF hands over scheme and host already lower-cased.
 * URLs are deliberately not parsed with `java.net.URI` (parser differences); same-origin is a
 * plain string rule.
 */
internal object SurferRequestPolicy {
    enum class Navigation { ALLOW, CANCEL, OPEN_EXTERNALLY }

    private const val ABOUT_BLANK = "about:blank"
    private val ORIGIN_OF = Regex("(?s)(http://[^/?#@\\s]+:[0-9]+)(?:[/?#].*)?")

    /** True when [url] is [origin] itself or continues it with `/`, `?` or `#`. Empty [origin] never matches. */
    fun isSameOrigin(url: String, origin: String): Boolean {
        if (origin.isEmpty()) return false
        if (url == origin) return true
        if (!url.startsWith(origin) || url.length <= origin.length) return false
        val c = url[origin.length]
        return c == '/' || c == '?' || c == '#'
    }

    /** Same origin, `data:`, `blob:<origin>/...` and `about:blank` only. Everything else is blocked. */
    fun isResourceAllowed(url: String, origin: String): Boolean {
        if (url.startsWith("data:") || url == ABOUT_BLANK) return true
        if (url.startsWith("blob:")) return isSameOrigin(url.removePrefix("blob:"), origin)
        return isSameOrigin(url, origin)
    }

    /** Same origin or `about:blank` navigate; a user-gesture, non-redirect `https://` link goes to the external browser. */
    fun navigation(url: String, origin: String, userGesture: Boolean, isRedirect: Boolean): Navigation {
        if (isSameOrigin(url, origin) || url == ABOUT_BLANK) return Navigation.ALLOW
        if (userGesture && !isRedirect && url.startsWith("https://")) return Navigation.OPEN_EXTERNALLY
        return Navigation.CANCEL
    }

    /** True when the navigation must be cancelled in the page (everything but [Navigation.ALLOW]). */
    fun cancelsNavigation(n: Navigation): Boolean = n != Navigation.ALLOW

    /** True when the resource request must be cancelled. */
    fun cancelsResource(url: String, origin: String): Boolean = !isResourceAllowed(url, origin)

    /** `http://127.0.0.1:1234/surfer/index.html#vt=...` becomes `http://127.0.0.1:1234`; null when not `http://host:port`. */
    fun originOf(pageUrl: String): String? = ORIGIN_OF.matchEntire(pageUrl)?.groupValues?.get(1)
}

private val VT_IN_TEXT = Regex("vt=[0-9a-f]{32}[0-9a-f]*")
private val VT_IN_PATH = Regex("/v/[0-9a-f]{32}[0-9a-f]*")

/** [redactWaveTokens], then viewer tokens (`vt=` or `/v/` plus 32 or more lower-case hex) become `vt=<redacted>` and `/v/<redacted>`. */
internal fun redactPageText(text: String): String =
    VT_IN_PATH.replace(VT_IN_TEXT.replace(redactWaveTokens(text), "vt=<redacted>"), "/v/<redacted>")

private const val MAX_LOG_CHARS = 500

/** Page text for one log line: [redactPageText] first, then cut to 500 chars (so a token cannot be split at the cut), then line breaks become spaces. */
internal fun oneLineForLog(text: String?): String =
    redactPageText(text ?: "").take(MAX_LOG_CHARS).replace('\r', ' ').replace('\n', ' ')
