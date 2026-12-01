package dev.rtlume.lsp

import java.util.concurrent.atomic.AtomicReference

/**
 * Tracks whether slang-server's WCP (waveform control protocol) link to an external viewer is still
 * usable, by reading slang's own stderr. One instance per slang process.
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
