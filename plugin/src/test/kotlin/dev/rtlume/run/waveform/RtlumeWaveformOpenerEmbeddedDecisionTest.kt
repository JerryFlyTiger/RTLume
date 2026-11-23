package dev.rtlume.run.waveform

import dev.rtlume.run.waveform.RtlumeWaveformOpener.EmbeddedAction
import dev.rtlume.run.waveform.embedded.BridgeState
import dev.rtlume.run.waveform.embedded.EmbeddedEligibility.Verdict
import junit.framework.TestCase

/**
 * M32 C2 fix 1: [RtlumeWaveformOpener.embeddedAction] is pure, so no platform is needed. This pins the mapping from
 * (state, hasClient, verdict) to the action, nothing more. That the send path does not consult `isAvailable` lives
 * in `decideAndOpen`; it is observable only on a machine without `surfer` on PATH (CI), see
 * [RtlumeWaveformOpenerEmbeddedFakeServerTest].
 */
class RtlumeWaveformOpenerEmbeddedDecisionTest : TestCase() {

    private val verdicts: List<Verdict?> = listOf(null) + Verdict.entries
    private val sendStates = setOf(BridgeState.ELIGIBLE, BridgeState.CONNECTING, BridgeState.LINKED)

    // D1
    fun testD1FullTableMatchesOracle() {
        for (state in BridgeState.entries) for (verdict in verdicts) for (hasClient in listOf(true, false)) {
            val action = RtlumeWaveformOpener.embeddedAction(state, hasClient, verdict)
            val shouldSend = hasClient && state in sendStates && verdict == Verdict.ELIGIBLE
            assertEquals("state=$state verdict=$verdict hasClient=$hasClient", shouldSend, action == EmbeddedAction.SEND)
        }
    }

    // D2
    fun testD2NoClientIsAlwaysNoClient() {
        for (state in BridgeState.entries) for (verdict in verdicts) {
            assertEquals("state=$state verdict=$verdict", EmbeddedAction.NO_CLIENT, RtlumeWaveformOpener.embeddedAction(state, false, verdict))
        }
    }

    // D3
    fun testD3BrokenIsAlwaysLinkLost() {
        for (verdict in verdicts) {
            assertEquals("verdict=$verdict", EmbeddedAction.LINK_LOST, RtlumeWaveformOpener.embeddedAction(BridgeState.BROKEN, true, verdict))
        }
    }

    // D4
    fun testD4StuckIsAlwaysFailedEvenWhenEligible() {
        for (verdict in verdicts) {
            assertEquals("verdict=$verdict", EmbeddedAction.FAILED, RtlumeWaveformOpener.embeddedAction(BridgeState.STUCK, true, verdict))
        }
    }

    // D5
    fun testD5NoneIsAlwaysFailed() {
        for (verdict in verdicts) {
            assertEquals("verdict=$verdict", EmbeddedAction.FAILED, RtlumeWaveformOpener.embeddedAction(BridgeState.NONE, true, verdict))
        }
    }

    /** A null verdict (could not be computed) must never send, in any sendable state. */
    fun testNullVerdictFailsClosed() {
        for (state in sendStates) {
            assertEquals("state=$state", EmbeddedAction.FAILED, RtlumeWaveformOpener.embeddedAction(state, true, null))
        }
    }

    /** Any verdict other than ELIGIBLE never sends, in any sendable state. */
    fun testNonEligibleVerdictFailsClosedInSendableStates() {
        val others = Verdict.entries.filter { it != Verdict.ELIGIBLE }
        assertTrue("expected at least one non-ELIGIBLE verdict", others.isNotEmpty())
        for (state in sendStates) for (verdict in others) {
            assertEquals("state=$state verdict=$verdict", EmbeddedAction.FAILED, RtlumeWaveformOpener.embeddedAction(state, true, verdict))
        }
    }
}
