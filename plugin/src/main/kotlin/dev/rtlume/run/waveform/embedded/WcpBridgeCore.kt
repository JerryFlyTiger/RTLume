package dev.rtlume.run.waveform.embedded

/** Writes one message to slang-server (framing and write spacing belong to the caller). */
interface SlangLink {
    fun send(json: String)
}

/** The embedded viewer page. */
interface ViewerLink {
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
 * Every method, and every read of [state], [lastLoad], [malformedCount] and [queueSize],
 * must happen on the same serial thread. A caller on another thread must publish the
 * state itself.
 *
 * The viewer's greeting is never forwarded, because slang already received the synthetic one.
 *
 * Replaying [lastLoad] uses a rebuilt `load` carrying only `source`. This assumes
 * slang's `load` has no other fields.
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

    val queueSize: Int get() = queue.size

    private var slangGreeting: String? = null
    private var currentViewer: String? = null
    // Invariant: when the queue is non-empty, its first entry is a load.
    private val queue = ArrayDeque<String>()

    // Set to the replayed URL when onViewerReady replays lastLoad. Cleared when the matching
    // waveforms_loaded is swallowed, when slang sends a well-formed load, or when a new viewer becomes ready.
    private var swallowLoadedUrl: String? = null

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

    fun onViewerReady(viewerId: String) {
        if (state == State.BROKEN) return
        currentViewer = viewerId
        // Defense in depth only. While the load branch of onSlangCommand clears the mark, a non-null mark
        // here means no load arrived since the last replay, so the replay below sets the same url again.
        // The load-branch clear is the one that matters: it alone covers a load arriving while a viewer
        // is present.
        swallowLoadedUrl = null
        slangGreeting?.let { viewer.send(it) }
        if (queue.isNotEmpty()) {
            val pending = queue.toList()
            queue.clear()
            pending.forEach { viewer.send(it) }
        } else {
            lastLoad?.let { last ->
                val replay = WcpJson.rewriteLoadSource(LOAD_TEMPLATE, last.url)
                if (replay != null) {
                    viewer.send(replay)
                    swallowLoadedUrl = last.url
                }
            }
        }
    }

    fun onViewerGone(viewerId: String) {
        if (viewerId != currentViewer) return
        currentViewer = null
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
            swallowLoadedUrl = null
            if (currentViewer != null) {
                viewer.send(rewritten)
            } else {
                queue.clear()
                queue.addLast(rewritten)
            }
            viewer.requestShow()
            return
        }
        if (currentViewer != null) {
            viewer.send(json)
        } else if (queue.isNotEmpty() && queue.size < maxQueue) {
            queue.addLast(json)
        }
    }

    private fun onViewerEvent(json: String, name: String) {
        var out = json
        if (name == "waveforms_loaded") {
            val source = WcpJson.waveformsLoadedSource(json)
            if (source != null) {
                if (source == swallowLoadedUrl) {
                    swallowLoadedUrl = null
                    return
                }
                val path = urls.pathFor(source)
                if (path != null) out = WcpJson.rewriteWaveformsLoadedSource(json, path) ?: json
            }
        }
        slang.send(out)
    }

    companion object {
        const val MAX_QUEUE: Int = 256
        private const val LOAD_TEMPLATE = """{"type":"command","command":"load","source":""}"""
    }
}
