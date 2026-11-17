package dev.rtlume.run.waveform.embedded

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger

/** App-level owner of the loopback HTTP server that serves Surfer and waveform files. */
@Service(Service.Level.APP)
class RtlumeSurferHttpServer : Disposable {

    val registry = WaveFileRegistry()

    val channels = ViewerChannelRegistry()
    val attach = AttachRegistry()

    private val server = SurferHttpServer(
        distRoot = SurferDistLocator::current,
        registry = registry,
        hookJs = { HOOK_JS },
        channels = channels,
        attach = attach,
    )

    private var disposed = false

    /** The server origin, or null when it could not start or the service is disposed. */
    @Synchronized
    fun ensureStarted(): String? {
        if (disposed) return null
        return try {
            server.start()
            server.origin
        } catch (e: Exception) {
            LOG.warn("Surfer HTTP server failed to start", e)
            null
        } catch (e: LinkageError) {
            // e.g. NoClassDefFoundError when the runtime has no jdk.httpserver module
            LOG.warn("Surfer HTTP server failed to start", e)
            null
        }
    }

    @Synchronized
    override fun dispose() {
        disposed = true
        channels.closeAll()
        server.stop()
    }

    companion object {
        private val LOG = Logger.getInstance(RtlumeSurferHttpServer::class.java)

        /** The page-side hook, loaded from `rtlume/surfer-hook.js`. A missing resource fails the index request with 500. */
        val HOOK_JS: String by lazy {
            val stream = RtlumeSurferHttpServer::class.java.getResourceAsStream("/rtlume/surfer-hook.js")
                ?: throw IllegalStateException("resource /rtlume/surfer-hook.js is missing")
            stream.use { String(it.readAllBytes(), Charsets.UTF_8) }
        }
    }
}
