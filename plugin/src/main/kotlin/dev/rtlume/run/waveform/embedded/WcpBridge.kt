package dev.rtlume.run.waveform.embedded

import com.intellij.openapi.diagnostic.Logger
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class BridgeState { NONE, ELIGIBLE, CONNECTING, LINKED, BROKEN, STUCK }

/**
 * Glue between the embedded Surfer HTTP server (viewer page, attach endpoint) and slang-server's WCP
 * TCP port. A plain class so pure JUnit tests can build it; [RtlumeWcpBridgeService] is the thin shell.
 *
 * Every [WcpBridgeCore] call, and the "current session" and "ready viewer" fields, live on one serial
 * thread (`RTLume WCP bridge`). HTTP threads and TCP reader threads only post tasks to it.
 * [lock] guards the cross-thread bookkeeping; nothing inside it calls the core, the host or does I/O.
 *
 * One slang start = one launch = one session = one core. The viewer channel belongs to the bridge and
 * survives sessions. The bridge never closes a TCP connection by itself, except on [dispose].
 */
class WcpBridge(
    private val http: RtlumeSurferHttpServer,
    private val timings: WcpTcpSession.Timings = WcpTcpSession.Timings(),
    private val readyTimeoutMillis: Long = 30_000,
) {
    /**
     * All callbacks run on the serial thread `RTLume WCP bridge`. They must not block and must not wait
     * for the EDT: a stuck callback stalls every session, every viewer message and the final dispose task.
     * [dispose] and a callback can race by a tiny window, so implementations must tolerate one more
     * callback arriving after [dispose] returned.
     */
    interface Host {
        fun requestShow()
        fun linkLost(reason: WcpTcpSession.CloseReason)

        /** slang asked to show the viewer but no viewer page reported ready within the timeout. At most once per `load` burst. */
        fun viewerNotReady() {}
    }

    data class Launch(val attachUrl: String, val token: String) {
        override fun toString() = "Launch(attachUrl=<redacted>, token=<redacted>)"
    }

    data class ViewerPage(val vt: String, val url: String) {
        override fun toString() = "ViewerPage(vt=<redacted>, url=<redacted>)"
    }

    @Volatile
    var host: Host? = null

    @Volatile
    private var stateField = BridgeState.NONE

    /** The state of the latest launch. */
    val state: BridgeState get() = stateField

    private val lock = Any()
    private var disposed = false
    private var latest: Session? = null
    private val live = LinkedHashSet<Session>()
    private var viewerChannel: ViewerChannel? = null
    private var viewerVt: String? = null

    // Serial thread only.
    private var current: Session? = null
    private var readyVt: String? = null
    private var readyTimer: ScheduledFuture<*>? = null

    /** Test seam: counts serial threads ever created. */
    internal val threadsCreated = AtomicInteger()

    /** Test seam: where viewer console lines go (already redacted and prefixed). */
    @Volatile
    internal var logSink: (String) -> Unit = { LOG.info(it) }

    private val executor = ScheduledThreadPoolExecutor(1) { r ->
        threadsCreated.incrementAndGet()
        Thread(r, "RTLume WCP bridge").also { it.isDaemon = true }
    }.apply {
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        removeOnCancelPolicy = true
    }

    private inner class Session(val origin: String) {
        lateinit var token: String

        // Guarded by [lock].
        var phase = BridgeState.ELIGIBLE
        var tcp: WcpTcpSession? = null

        val mapper = WaveUrlMapper(origin, http.registry, this)
        val core = WcpBridgeCore(
            slang = object : SlangLink {
                override fun send(json: String) {
                    val t = synchronized(lock) { tcp }
                    t?.send(json)
                }
            },
            viewer = object : ViewerLink {
                override fun send(json: String) {
                    try {
                        if (current !== this@Session) return
                        val ch = synchronized(lock) { viewerChannel }
                        ch?.send(json)
                    } catch (e: Throwable) {
                        LOG.warn("WCP viewer send failed", e)
                    }
                }

                override fun requestShow() {
                    if (current !== this@Session) return
                    if (synchronized(lock) { disposed }) return
                    armReadyTimer(this@Session)
                    try {
                        host?.requestShow()
                    } catch (e: Throwable) {
                        LOG.warn("WCP host.requestShow failed", e)
                    }
                }
            },
            urls = mapper,
        )
    }

    /** Runs [task] on the serial thread. Never throws; a throwing task is logged and the thread lives on. */
    private fun post(task: () -> Unit) {
        try {
            executor.execute {
                try {
                    task()
                } catch (e: Throwable) {
                    LOG.warn("WCP bridge task failed", e)
                }
            }
        } catch (_: RejectedExecutionException) {
            // disposed
        }
    }

    /** Serial thread only. Starts the "no /ready" countdown unless a viewer is ready or one is already counting. */
    private fun armReadyTimer(session: Session) {
        if (readyVt != null || readyTimer != null) return
        try {
            readyTimer = executor.schedule(
                { post { onReadyTimeout(session) } },
                readyTimeoutMillis,
                TimeUnit.MILLISECONDS,
            )
        } catch (_: RejectedExecutionException) {
            // disposed
        }
    }

    /** Serial thread only. */
    private fun onReadyTimeout(session: Session) {
        readyTimer = null
        if (readyVt == null && current === session && !synchronized(lock) { disposed }) {
            try {
                host?.viewerNotReady()
            } catch (e: Throwable) {
                LOG.warn("WCP host.viewerNotReady failed", e)
            }
        }
    }

    /** Moves [s] to [phase] unless it already ended. Returns true when [s] is the latest launch. [state] follows it only until [dispose]; afterwards it stays NONE. */
    private fun setPhase(s: Session, phase: BridgeState): Boolean = synchronized(lock) {
        if (s.phase == BridgeState.BROKEN || s.phase == BridgeState.STUCK) return@synchronized false
        s.phase = phase
        val isLatest = latest === s
        if (isLatest && !disposed) stateField = phase
        isLatest
    }

    /** C1 calls this before starting slang-server. Null when disposed or the HTTP server is unavailable. */
    fun prepareLaunch(): Launch? {
        if (synchronized(lock) { disposed }) return null
        val origin = http.ensureStarted() ?: return null
        val session = Session(origin)
        val staleToken: String?
        synchronized(lock) {
            if (disposed) return null
            val prev = latest
            staleToken = if (prev != null && prev.phase == BridgeState.ELIGIBLE) prev.token else null
            if (prev != null && staleToken != null) live.remove(prev)
            latest = session
            live.add(session)
            session.token = http.attach.register(attachHandler(session))
            stateField = BridgeState.ELIGIBLE
        }
        staleToken?.let { http.attach.unregister(it) }
        return Launch("$origin/wcp/attach", session.token)
    }

    /** C1 calls this when slang-server is about to start without the embedded viewer. Idempotent. */
    fun clearLaunch() {
        val staleToken: String?
        synchronized(lock) {
            if (disposed) return
            val prev = latest
            staleToken = if (prev != null && prev.phase == BridgeState.ELIGIBLE) prev.token else null
            if (prev != null && staleToken != null) live.remove(prev)
            latest = null
            stateField = BridgeState.NONE
        }
        staleToken?.let { http.attach.unregister(it) }
    }

    private fun attachHandler(session: Session) = AttachRegistry.Handler { port ->
        val tcp: WcpTcpSession
        synchronized(lock) {
            if (disposed || latest !== session || session.phase != BridgeState.ELIGIBLE) return@Handler false
            session.phase = BridgeState.CONNECTING
            stateField = BridgeState.CONNECTING
            tcp = WcpTcpSession(port, tcpEvents(session), timings)
            session.tcp = tcp
        }
        // Posted before start(), so it precedes every onMessage task.
        post {
            // Attaching a new session clears the previous session's timer: it would fire with `current !== old` and notify nobody,
            // but would still block the new session from arming its own. A session attaches only once (phase guard).
            readyTimer?.cancel(false)
            readyTimer = null
            current = session
            readyVt?.let { session.core.onViewerReady(it) }
        }
        tcp.start()
        true
    }

    private fun tcpEvents(session: Session) = object : WcpTcpSession.Events {
        override fun onMessage(json: String) {
            post {
                session.core.onSlangMessage(json)
                if (session.core.state == WcpBridgeCore.State.LINKED) {
                    val connecting = synchronized(lock) { session.phase == BridgeState.CONNECTING }
                    if (connecting) setPhase(session, BridgeState.LINKED)
                }
            }
        }

        override fun onClosed(reason: WcpTcpSession.CloseReason) {
            post {
                session.core.onSlangDisconnected()
                http.registry.release(session)
                http.attach.unregister(session.token)
                val end = if (reason == WcpTcpSession.CloseReason.CONNECT_FAILED) BridgeState.STUCK else BridgeState.BROKEN
                val isLatest = setPhase(session, end)
                val notify = synchronized(lock) {
                    live.remove(session)
                    isLatest && !disposed
                }
                if (notify && reason != WcpTcpSession.CloseReason.CLOSED_BY_OWNER) {
                    try {
                        host?.linkLost(reason)
                    } catch (e: Throwable) {
                        LOG.warn("WCP host.linkLost failed", e)
                    }
                }
            }
        }
    }

    /**
     * D calls this before building the page. Opens the new channel first and retires the previous viewer only after
     * that succeeded. When no channel can be opened this returns null and the previous viewer is kept.
     */
    fun openViewer(): ViewerPage? {
        if (synchronized(lock) { disposed }) return null
        val origin = http.ensureStarted() ?: return null
        val channel = http.channels.open(viewerListener()) ?: return null
        val old: String?
        val rejected: Boolean
        synchronized(lock) {
            rejected = disposed
            old = if (rejected) null else viewerVt
            if (!rejected) {
                viewerChannel = channel
                viewerVt = channel.vt
            }
        }
        if (rejected) {
            http.channels.close(channel.vt)
            return null
        }
        if (old != null) retireViewer(old)
        return ViewerPage(channel.vt, "$origin/surfer/index.html#vt=${channel.vt}")
    }

    fun closeViewer(vt: String) {
        val mine = synchronized(lock) {
            if (viewerVt != vt) false else {
                viewerVt = null
                viewerChannel = null
                true
            }
        }
        if (mine) retireViewer(vt)
    }

    /** Closes [vt] through the registry and tells the core. Does not release wave tokens. */
    private fun retireViewer(vt: String) {
        http.channels.close(vt)
        post {
            if (readyVt == vt) readyVt = null
            current?.core?.onViewerGone(vt)
        }
    }

    private fun viewerListener() = object : ViewerChannel.Listener {
        override fun onReady(vt: String) {
            post {
                val ch = synchronized(lock) { if (viewerVt == vt) viewerChannel else null } ?: return@post
                ch.accept()
                readyVt = vt
                readyTimer?.cancel(false)
                readyTimer = null
                current?.core?.onViewerReady(vt)
            }
        }

        override fun onMessage(vt: String, json: String) {
            post { current?.core?.onViewerMessage(vt, json) }
        }

        override fun onLog(vt: String, text: String) {
            try {
                logSink(formatViewerLog(text))
            } catch (e: Throwable) {
                LOG.warn("WCP viewer log failed", e)
            }
        }
    }

    /** Idempotent, never throws, never blocks. Does not dispose [http]. */
    fun dispose() {
        val sessions: List<Session>
        val vt: String?
        synchronized(lock) {
            if (disposed) return
            disposed = true
            stateField = BridgeState.NONE
            sessions = live.toList()
            vt = viewerVt
            viewerVt = null
            viewerChannel = null
        }
        for (s in sessions) {
            try {
                http.attach.unregister(s.token)
            } catch (e: Throwable) {
                LOG.warn("WCP dispose: unregister failed", e)
            }
            try {
                synchronized(lock) { s.tcp }?.close()
            } catch (e: Throwable) {
                LOG.warn("WCP dispose: tcp close failed", e)
            }
        }
        try {
            if (vt != null) http.channels.close(vt)
        } catch (e: Throwable) {
            LOG.warn("WCP dispose: channel close failed", e)
        }
        if (sessions.isNotEmpty()) {
            post {
                for (s in sessions) {
                    try {
                        s.core.onSlangDisconnected()
                    } finally {
                        http.registry.release(s)
                    }
                }
            }
        }
        try {
            executor.shutdown()
        } catch (e: Throwable) {
            LOG.warn("WCP dispose: shutdown failed", e)
        }
    }

    private companion object {
        val LOG = Logger.getInstance(WcpBridge::class.java)
    }
}

private val WAVE_TOKEN_IN_PATH = Regex("/w/[0-9a-f]{8,}")

/** Replaces `/w/<8+ hex>` with `/w/<redacted>` so wave tokens (even truncated or adjacent ones) never reach the log. */
internal fun redactWaveTokens(text: String): String = WAVE_TOKEN_IN_PATH.replace(text) { "/w/<redacted>" }

internal fun formatViewerLog(text: String): String = "WCP viewer log: " + redactWaveTokens(text)
