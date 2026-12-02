package dev.rtlume.run.waveform

import dev.rtlume.lsp.SlangWcpSentinel
import dev.rtlume.lsp.SlangWcpSentinel.State
import dev.rtlume.run.waveform.RtlumeWaveformOpener.WcpGuard
import org.junit.Assert.assertEquals
import org.junit.Test

/** M33 S2a: the pure sentinel gate, driven by a real [SlangWcpSentinel] fed stderr lines. */
class RtlumeWaveformOpenerWcpGuardTest {
    private fun awaiting() = SlangWcpSentinel().apply { markSent() }

    private fun linked() = awaiting().apply { feed("WCP connection established\n") }

    private fun dead() = linked().apply { feed("WCP server disconnected\n") }

    @Test
    fun nullSentinelSends() {
        assertEquals(WcpGuard.SEND, RtlumeWaveformOpener.wcpGuard(null))
    }

    @Test
    fun freshSendsAndBecomesAwaiting() {
        val s = SlangWcpSentinel()
        assertEquals(State.FRESH, s.state)
        assertEquals(WcpGuard.SEND, RtlumeWaveformOpener.wcpGuard(s))
        assertEquals(State.AWAITING, s.state)
    }

    @Test
    fun linkedSendsAndStaysLinked() {
        val s = linked()
        assertEquals(WcpGuard.SEND, RtlumeWaveformOpener.wcpGuard(s))
        assertEquals(State.LINKED, s.state)
    }

    @Test
    fun awaitingIsNotConnected() {
        val s = awaiting()
        assertEquals(WcpGuard.NOT_CONNECTED, RtlumeWaveformOpener.wcpGuard(s))
        assertEquals(State.AWAITING, s.state)
    }

    @Test
    fun deadIsLinkLost() {
        val s = dead()
        assertEquals(State.DEAD, s.state)
        assertEquals(WcpGuard.LINK_LOST, RtlumeWaveformOpener.wcpGuard(s))
    }

    @Test
    fun freshSecondCallIsBlocked() {
        val s = SlangWcpSentinel()
        assertEquals(WcpGuard.SEND, RtlumeWaveformOpener.wcpGuard(s))
        assertEquals(WcpGuard.NOT_CONNECTED, RtlumeWaveformOpener.wcpGuard(s))
    }
}
