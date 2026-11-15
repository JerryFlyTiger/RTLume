package dev.rtlume.run.waveform.embedded

import java.net.URLEncoder

/** [UrlMapper] backed by [WaveFileRegistry]: `<origin>/w/<token>/<percent-encoded basename>`. */
class WaveUrlMapper(
    private val origin: String,
    private val registry: WaveFileRegistry,
    private val owner: Any,
) : UrlMapper {

    private val issued = HashMap<String, String>()

    override fun urlFor(path: String): String {
        val token = registry.register(owner, path)
        // No Paths.get here: an odd path (NUL) must not throw.
        val name = WaveFileRegistry.baseNameOf(path)
        val url = "$origin/w/$token/${encode(name)}"
        synchronized(issued) { issued[url] = path }
        return url
    }

    /** The path for a URL this mapper issued whose token is still registered; null otherwise. */
    override fun pathFor(url: String): String? {
        val path = synchronized(issued) { issued[url] } ?: return null
        val token = url.substringAfter("/w/", "").substringBefore('/')
        return if (registry.isRegistered(token)) path else null
    }

    private fun encode(name: String): String = URLEncoder.encode(name, Charsets.UTF_8).replace("+", "%20")
}
