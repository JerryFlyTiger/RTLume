package dev.rtlume.run.waveform.embedded

/** Writes one message to slang-server (framing and write spacing belong to the caller). */
interface SlangLink {
    /** Must not throw: an exception leaves the core's state half-updated. */
    fun send(json: String)
}

/** The embedded viewer page. */
interface ViewerLink {
    /** Must not throw: an exception mid-release leaves the core's state half-updated. */
    fun send(json: String)

    /** Asks the IDE to make the viewer visible. */
    fun requestShow()
}

interface UrlMapper {
    fun urlFor(path: String): String

    /** The original path for a URL previously produced by [urlFor], or null if unknown. */
    fun pathFor(url: String): String?
}

/**
 * Pure WCP bridge state machine (architect.md section 2). No threads, sleeps or clock.
 *
 * Every method, and every read of [state], [lastLoad], [malformedCount] and [heldCount],
 * must happen on the same serial thread. A caller on another thread must publish the
 * state itself.
 *
 * The viewer's greeting is never forwarded, because slang already received the synthetic one.
 *
 * The viewer handles `load` asynchronously: commands sent before its `waveforms_loaded` are lost, and
 * commands sent while an older waveform is loaded apply to that one. So after a `load`, every other
 * command from slang is held until the current viewer reports `waveforms_loaded` for [lastLoad]'s URL.
 * Two cases drop a command instead of holding it: there is no viewer and this load was already confirmed
 * by an earlier viewer, or `held` is full (the newest command is dropped).
 * A replay to a new viewer sends the stored rewritten `load` only; held commands are released
 * by that viewer's `waveforms_loaded`, and the replay's own event is swallowed once slang has seen one.
 *
 * Known and accepted limits:
 * - If the viewer never answers `waveforms_loaded` (load failed) and no viewer has confirmed this load,
 *   held commands stay held until a later viewer reports `waveforms_loaded` for [lastLoad]'s URL, or the
 *   next `load` clears them. If an earlier viewer already confirmed this load, held commands are dropped
 *   as soon as the current viewer is gone. The core reads no clock, so there is no timeout.
 * - Matching is exact string equality. If the wasm viewer reports a `source` that differs from the URL
 *   sent, held commands are never released.
 * - Two consecutive `load`s of the same URL: the first `waveforms_loaded` already releases, and the
 *   second `waveforms_loaded` is forwarded to slang again as an ordinary event. This means a second `load`
 *   sent before the first has finished; the wasm viewer's behavior when loads overlap has not been
 *   measured (sequential loads of one small VCD emitted an event in 10 of 10 measured runs).
 */
class WcpBridgeCore(
    private val slang: SlangLink,
    private val viewer: ViewerLink,
    private val urls: UrlMapper,
    private val maxQueue: Int = MAX_QUEUE,
) {
    enum class State { WAITING_GREETING, LINKED, BROKEN }

    data class LastLoad(val path: String, val url: String)

    var state: State = State.WAITING_GREETING
        private set

    var lastLoad: LastLoad? = null
        private set

    /** Messages dropped as unparseable or wrongly shaped; for diagnostics and tests. */
    var malformedCount: Int = 0
        private set

    /** Number of held non-load commands (the `load` itself is not counted). */
    val heldCount: Int get() = held.size

    private var slangGreeting: String? = null
    private var currentViewer: String? = null

    // The last well-formed load, with its source rewritten to the URL. Replayed to every new viewer.
    private var lastLoadJson: String? = null

    // Whether any viewer has answered waveforms_loaded for this lastLoad.
    private var confirmed = false

    // Whether the current viewer has answered waveforms_loaded for lastLoad.url.
    private var viewerLoaded = false

    // Non-load commands from slang, verbatim, waiting for viewerLoaded.
    private val held = ArrayDeque<String>()

    fun onSlangMessage(json: String) {
        if (state == State.BROKEN) return
        when (val msg = WcpJson.classifySlang(json)) {
            is WcpJson.SlangMessage.Malformed -> malformedCount++
            is WcpJson.SlangMessage.Greeting -> onSlangGreeting(json, msg)
            is WcpJson.SlangMessage.Command -> onSlangCommand(json, msg.name)
        }
    }

    fun onSlangDisconnected() {
        state = State.BROKEN
    }

    /**
     * Without a preceding [onViewerGone], replacing the viewer keeps `held`; the new viewer's
     * `waveforms_loaded` releases it.
     */
    fun onViewerReady(viewerId: String) {
        if (state == State.BROKEN) return
        currentViewer = viewerId
        viewerLoaded = false
        slangGreeting?.let { viewer.send(it) }
        lastLoadJson?.let { viewer.send(it) }
    }

    fun onViewerGone(viewerId: String) {
        if (viewerId != currentViewer) return
        currentViewer = null
        viewerLoaded = false
        if (confirmed) held.clear()
    }

    fun onViewerMessage(viewerId: String, json: String) {
        if (state == State.BROKEN || viewerId != currentViewer) return
        when (val msg = WcpJson.classifyViewer(json)) {
            WcpJson.ViewerMessage.Malformed -> malformedCount++
            WcpJson.ViewerMessage.Greeting, WcpJson.ViewerMessage.Response, WcpJson.ViewerMessage.Error -> Unit
            is WcpJson.ViewerMessage.Event -> onViewerEvent(json, msg.name)
        }
    }

    private fun onSlangGreeting(json: String, msg: WcpJson.SlangMessage.Greeting) {
        if (msg.version != "0") {
            malformedCount++
            return
        }
        slangGreeting = json
        state = State.LINKED
        slang.send(WcpJson.SYNTHETIC_GREETING)
        if (currentViewer != null) {
            viewer.send(json)
        }
    }

    private fun onSlangCommand(json: String, name: String) {
        if (name == "load") {
            val path = WcpJson.loadSource(json)
            if (path == null) {
                malformedCount++
                return
            }
            val url = urls.urlFor(path)
            val rewritten = WcpJson.rewriteLoadSource(json, url)
            if (rewritten == null) {
                malformedCount++
                return
            }
            lastLoad = LastLoad(path, url)
            lastLoadJson = rewritten
            confirmed = false
            viewerLoaded = false
            held.clear()
            if (currentViewer != null) viewer.send(rewritten)
            viewer.requestShow()
            return
        }
        if (lastLoad == null) {
            if (currentViewer != null) viewer.send(json)
            return
        }
        if (currentViewer != null && viewerLoaded) {
            viewer.send(json)
        } else if (!confirmed || currentViewer != null) {
            if (held.size < maxQueue) held.addLast(json)
        }
    }

    private fun onViewerEvent(json: String, name: String) {
        var out = json
        if (name == "waveforms_loaded") {
            val source = WcpJson.waveformsLoadedSource(json)
            if (source != null) {
                val last = lastLoad
                if (last != null && source == last.url && !viewerLoaded) {
                    viewerLoaded = true
                    while (held.isNotEmpty()) viewer.send(held.removeFirst())
                    if (confirmed) return
                    confirmed = true
                }
                val path = urls.pathFor(source)
                if (path != null) out = WcpJson.rewriteWaveformsLoadedSource(json, path) ?: json
            }
        }
        slang.send(out)
    }

    companion object {
        const val MAX_QUEUE: Int = 256
    }
}
