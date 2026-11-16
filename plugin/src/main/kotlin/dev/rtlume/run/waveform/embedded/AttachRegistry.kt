package dev.rtlume.run.waveform.embedded

import com.intellij.openapi.diagnostic.Logger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * One-shot attach tokens. The first attach with a token calls its handler; any later attach with
 * the same token answers [Result.EXTERNAL] without calling it.
 */
class AttachRegistry {
    fun interface Handler {
        /**
         * Must return at once. True means the embedded viewer takes the connection.
         * After [unregister] returns, one `attach` call that was already in progress can still
         * reach the handler; the handler must tolerate that.
         */
        fun attach(port: Int): Boolean
    }

    enum class Result { UNKNOWN_TOKEN, EMBEDDED, EXTERNAL }

    private class Slot(val tokenBytes: ByteArray, val handler: Handler, var used: Boolean = false)

    private val lock = Any()
    private val random = SecureRandom()
    private val slots = HashMap<String, Slot>()

    fun register(handler: Handler): String = synchronized(lock) {
        var token: String
        do {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            token = bytes.joinToString("") { "%02x".format(it) }
        } while (slots.containsKey(token))
        slots[token] = Slot(token.toByteArray(Charsets.UTF_8), handler)
        token
    }

    fun unregister(token: String) {
        synchronized(lock) { slots.remove(token) }
    }

    fun attach(token: String, port: Int): Result {
        val probe = token.toByteArray(Charsets.UTF_8)
        val handler = synchronized(lock) {
            // Compare against every registered token, constant time per comparison; no map lookup.
            var found: Slot? = null
            for (slot in slots.values) {
                if (MessageDigest.isEqual(slot.tokenBytes, probe)) found = slot
            }
            val slot = found ?: return Result.UNKNOWN_TOKEN
            if (slot.used) return Result.EXTERNAL
            slot.used = true
            slot.handler
        }
        return try {
            if (handler.attach(port)) Result.EMBEDDED else Result.EXTERNAL
        } catch (e: Exception) {
            LOG.warn("attach handler failed; answering external", e)
            Result.EXTERNAL
        }
    }

    private companion object {
        val LOG = Logger.getInstance(AttachRegistry::class.java)
    }
}
