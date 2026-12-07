package dev.rtlume.lsp

import java.util.concurrent.atomic.AtomicReference

/**
 * Tracks whether slang-server's WCP (waveform control protocol) link to an external viewer is still
 * usable, by reading slang's own stderr. One instance per stderr stream (see below for darkfield).
 *
 * Why stderr: when the viewer goes away (window closed, `wcp_server_stop`, greeting timeout, recv or
 * select failure, ...), slang's WCP client always prints one line starting with `WCP ` or `Problem `
 * right before it calls `stop()`. The next `slang.openWaveform` on a stopped client aborts the whole
 * server (SIGABRT; upstream issue #622). Process liveness is not a usable signal: a killed viewer
 * stays a zombie that `ProcessHandle` still lists as alive.
 *
 * Misjudgement is biased toward "believed disconnected": any line that starts with `WCP ` or
 * `Problem ` and is not known to be harmless means [State.DEAD]. A wrongly blocked open only costs
 * the external viewer until the server restarts; a wrongly allowed one crashes the server and takes
 * diagnostics and navigation with it.
 *
 * The un-trimmed line start is classified, plus a fallback: a line that does not start with `WCP `/`Problem `
 * but contains one of the stop phrases anywhere is DEAD (an interleaved write from another thread can put a
 * stop line behind someone else's half line). `Info Notif: ... (creating WCP)` and ` <---`
 * trace lines are otherwise ignored. The state is atomic because the stderr listener and the opener run on
 * different threads.
 *
 * One sentinel watches one stderr stream, but under darkfield-lsp that stream is fed by several slang processes
 * one after another: darkfield restarts slang when its stdout closes, and the child's stderr is inherited
 * (`Child.cpp` does not take it over). The new slang has a brand-new WCP, so a sentinel left in DEAD would block
 * forever, and one left in LINKED would skip the AWAITING protection (the first open would go out as if the link
 * were established). Both are therefore reset to FRESH. AWAITING is kept on purpose (see below).
 * slang prints `INFO: Server started with pid: N` while handling `initialize`, before replying (upstream
 * `src/SlangServer.cpp:97` @34c5373, inside `getInitialize`; written in a single `fwrite` by
 * `include/util/Log.h:44-51`). darkfield sends initialize first on a restart, so this line precedes the initialize
 * response and the queue is released only after the response. Every such line takes DEAD and LINKED back to FRESH.
 *
 * AWAITING is kept on purpose: darkfield queues requests that arrive during the backoff and releases them once the new
 * slang has answered initialize. The queueing happens in `toSlang`, the queue is kept across the restart in
 * `slangRestarted`, and it is released after the initialize response in `fromSlang` (the `restartInitId_` branch)
 * (darkfield `Router.cpp`). The open that put us in AWAITING may therefore be about to reach the new slang; washing
 * it to FRESH would let a second open go out during the first WCP greeting. With AWAITING kept, the new slang's
 * `WCP connection established` / stop line moves it to LINKED / DEAD.
 *
 * Every STARTED line resets, including the first one. On one stderr stream a slang's STARTED line always precedes
 * that slang's own WCP lines (same pipe, single reader thread). So the first STARTED line on a stream can only meet
 * FRESH or AWAITING; a DEAD or LINKED met by a later one was left by an earlier slang, which is what the reset is
 * for. The reset leaves AWAITING alone, so a first line that reaches the plugin after the
 * first open (stdout and stderr are separate pipes) does not wash AWAITING back to FRESH. A direct slang prints only
 * that one line and it arrives in FRESH or AWAITING, so behaviour there is unchanged. Only `startsWith` is used,
 * with no "anywhere in the line" fallback: a false reset lets an open through (dangerous), a missed one only blocks
 * (safe).
 *
 * Known limitations:
 * - Over-blocking (safe direction): AWAITING can be left over from a slang that never answered. Entry points: the
 *   open was stuck on the old slang, which died (the request got -32803), or the open sat in darkfield's queue and
 *   the new slang died again before replying to initialize (`Router.cpp` `slangDown` clears the queue and answers
 *   -32803). An error response only makes `sendRequestSync` return null, which the plugin treats as sent: that open
 *   has no fallback and no notification, and every later open takes the NOT_CONNECTED fallback until the language
 *   server is restarted.
 * - Under-blocking (dangerous direction, but the same before the reset existed, so not a regression): if LINKED was
 *   left over, an open sent during the backoff goes out and is queued; after the reset to FRESH a second open can go
 *   out during the new slang's greeting and reach the upstream #622 crash path.
 * - If upstream rewords the STARTED line the reset silently stops working and we fall back to the previous behaviour
 *   after a slang restart: over-blocking for a leftover DEAD, and the under-blocking above for a leftover LINKED.
 */
class SlangWcpSentinel internal constructor(
    /** Tests pass a hook that runs right after every state read (`AtomicReference.get()` is final, so no subclass seam). */
    private val afterRead: () -> Unit,
) {
    constructor() : this({})

    enum class State { FRESH, AWAITING, LINKED, DEAD }

    private val stateRef = AtomicReference(State.FRESH)

    private fun readState(): State = stateRef.get().also { afterRead() }
    private val lineBuf = StringBuilder()

    val state: State get() = readState()

    fun canSend(): Boolean = state.let { it == State.FRESH || it == State.LINKED }

    /** FRESH -> AWAITING only; LINKED stays LINKED (slang then logs `reusing WCP`), AWAITING and DEAD unchanged. */
    fun markSent() {
        tryMarkSent()
    }

    /**
     * Atomic check-and-mark for the opener: FRESH -> AWAITING returns true, LINKED returns true and stays
     * LINKED, AWAITING and DEAD return false. Of several concurrent callers on FRESH exactly one gets true.
     */
    fun tryMarkSent(): Boolean {
        while (true) {
            when (readState()) {
                State.FRESH -> if (stateRef.compareAndSet(State.FRESH, State.AWAITING)) return true
                State.LINKED -> return true
                State.AWAITING, State.DEAD -> return false
            }
        }
    }

    /** Feeds raw stderr text; chunks may split a line or hold several. `\r\n` and `\n` both end a line. */
    @Synchronized
    fun feed(chunk: String) {
        for (c in chunk) {
            when (c) {
                '\n' -> endLine()
                '\r' -> Unit // only meaningful before '\n'; never part of a classified prefix
                else -> {
                    if (lineBuf.length < MAX_LINE) lineBuf.append(c)
                }
            }
        }
    }

    private fun endLine() {
        val line = lineBuf.toString()
        lineBuf.setLength(0)
        classify(line)
    }

    private fun classify(line: String) {
        if (line.startsWith(STARTED)) {
            // A new slang has a new WCP: DEAD and LINKED go back to FRESH, AWAITING stays (see class KDoc).
            stateRef.updateAndGet { if (it == State.AWAITING) it else State.FRESH }
            return
        }
        val wcp = line.startsWith("WCP ")
        if (!wcp && !line.startsWith("Problem ")) {
            // stderr is written in two syscalls (text, then endl) and another thread can slip in between, leaving
            // a stop line glued behind someone else's half line. Phrases that always precede stop() count anywhere.
            if (STOP_PHRASES.any { line.contains(it) }) stateRef.set(State.DEAD)
            return
        }
        if (wcp && line.startsWith(ESTABLISHED)) {
            stateRef.updateAndGet { if (it == State.DEAD) it else State.LINKED }
            return
        }
        if (wcp && HARMLESS.any { line.startsWith(it) }) return
        stateRef.set(State.DEAD)
    }

    private companion object {
        const val MAX_LINE = 4096
        const val ESTABLISHED = "WCP connection established"
        const val STARTED = "INFO: Server started with pid:"

        // Only phrases that can show up once LINKED. `Problem creating/binding/discovering/listening/accepting WCP ...`
        // (WcpClient.cpp :105-143) also call stop() but only print before ESTABLISHED (state FRESH/AWAITING), so
        // missing one glued behind a half line never lets an open through. Do not add ESTABLISHED to the fallback:
        // a wrong match there would let an open through.
        // WcpClient.cpp @34c5373 :168-200 and WcpClient.h :105-118; each is printed right before stop().
        val STOP_PHRASES = listOf(
            "WCP server disconnected",
            "WCP recv() failure",
            "WCP select() failure",
            "WCP timed out waiting",
            "WCP greeting was not",
            "WCP greeting did not contain",
            "Problem decoding WCP greeting",
        )
        // WcpClient.cpp @34c5373 :215-251; none of these call stop().
        val HARMLESS = listOf("WCP S2C MESSAGE:", "WCP S2C decode error", "WCP S2C event decode error", "WCP S2C Error:")
    }
}
