package dev.rtlume.run.waveform.embedded

import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths
import java.security.SecureRandom

/**
 * Token to waveform path table. A token is 128 random bits as 32 lowercase hex digits.
 * Existence of the file is not checked here; the server checks it per request.
 * Paths are stored as strings and only converted in [resolve], so an odd path (for example one
 * containing NUL) never makes [register] throw; it just never resolves.
 */
class WaveFileRegistry {

    private val lock = Any()
    private val random = SecureRandom()
    private val byToken = HashMap<String, String>()
    private val byOwner = HashMap<Any, HashMap<String, String>>()

    fun register(owner: Any, path: String): String = synchronized(lock) {
        val tokens = byOwner.getOrPut(owner) { HashMap() }
        tokens.getOrPut(path) {
            var token: String
            do {
                val bytes = ByteArray(16)
                random.nextBytes(bytes)
                token = bytes.joinToString("") { "%02x".format(it) }
            } while (byToken.containsKey(token))
            byToken[token] = path
            token
        }
    }

    /** The registered path, or null when the token is unknown or its path is not a valid [Path]. */
    fun resolve(token: String): Path? {
        val raw = synchronized(lock) { byToken[token] } ?: return null
        return try {
            Paths.get(raw)
        } catch (e: InvalidPathException) {
            null
        }
    }

    /** True while [token] is registered, whether or not its path converts to a [Path]. */
    fun isRegistered(token: String): Boolean = rawPath(token) != null

    /** The path string exactly as registered, or null when [token] is unknown. */
    fun rawPath(token: String): String? = synchronized(lock) { byToken[token] }

    fun release(owner: Any) {
        synchronized(lock) {
            byOwner.remove(owner)?.values?.forEach { byToken.remove(it) }
        }
    }

    companion object {
        private val TOKEN_SHAPE = Regex("[0-9a-f]{32}")
        fun isTokenShape(s: String): Boolean = TOKEN_SHAPE.matches(s)

        /** File name of a registered path string; no Paths.get, so an odd path (NUL) never throws. */
        fun baseNameOf(path: String): String = path.substringAfterLast('/').ifEmpty { path }
    }
}
