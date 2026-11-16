package dev.rtlume.run.waveform.embedded

import java.security.SecureRandom

/** Live viewer channels keyed by vt (128 random bits as 32 lowercase hex digits). */
class ViewerChannelRegistry(
    private val pollTimeoutMillis: Long = ViewerChannel.POLL_TIMEOUT_MILLIS,
    private val maxChannels: Int = MAX_CHANNELS,
) {
    private val lock = Any()
    private val random = SecureRandom()
    private val channels = HashMap<String, ViewerChannel>()

    /** A new channel, or null when [maxChannels] are already alive. */
    fun open(listener: ViewerChannel.Listener): ViewerChannel? = synchronized(lock) {
        pruneClosed()
        if (channels.size >= maxChannels) return null
        var vt: String
        do {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            vt = bytes.joinToString("") { "%02x".format(it) }
        } while (channels.containsKey(vt))
        val channel = ViewerChannel(vt, listener, pollTimeoutMillis)
        channels[vt] = channel
        channel
    }

    /** The open channel, or null when [vt] is malformed, unknown or closed. */
    fun get(vt: String): ViewerChannel? {
        if (!isVtShape(vt)) return null
        return synchronized(lock) { channels[vt] }?.takeUnless { it.isClosed }
    }

    fun close(vt: String) {
        val channel = synchronized(lock) { channels.remove(vt) }
        channel?.close()
    }

    fun closeAll() {
        val all = synchronized(lock) {
            val copy = channels.values.toList()
            channels.clear()
            copy
        }
        all.forEach { it.close() }
    }

    val size: Int get() = synchronized(lock) {
        pruneClosed()
        channels.size
    }

    /** Drops channels closed directly (not through [close]). Caller holds [lock]. */
    private fun pruneClosed() {
        channels.values.removeAll { it.isClosed }
    }

    companion object {
        const val MAX_CHANNELS = 16
        private val VT_SHAPE = Regex("[0-9a-f]{32}")
        fun isVtShape(s: String): Boolean = VT_SHAPE.matches(s)
    }
}
