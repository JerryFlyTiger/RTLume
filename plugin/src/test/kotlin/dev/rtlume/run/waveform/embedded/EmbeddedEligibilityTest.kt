package dev.rtlume.run.waveform.embedded

import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import dev.rtlume.run.waveform.RtlumeWcpCommandResolver
import dev.rtlume.run.waveform.RtlumeWcpCommandResolver.Resolution
import dev.rtlume.settings.RtlumeWaveformViewerMode
import dev.rtlume.settings.RtlumeWaveformViewerMode.EMBEDDED_WHEN_AVAILABLE
import dev.rtlume.settings.RtlumeWaveformViewerMode.EXTERNAL
import dev.rtlume.run.waveform.embedded.EmbeddedEligibility.Verdict
import junit.framework.TestCase

/** M32 C1b: [EmbeddedEligibility.decide] is pure, so no platform is needed. */
class EmbeddedEligibilityTest : TestCase() {

    private class FakeHost(val supported: Boolean = true, val throws: Boolean = false, val error: Throwable? = null) : EmbeddedWaveformHost {
        var supportedCalls = 0
        override fun isSupported(): Boolean {
            supportedCalls++
            if (error != null) throw error
            if (throws) throw IllegalStateException("boom")
            return supported
        }

        override fun show(project: Project) {}
    }

    private val defaultRes = Resolution(RtlumeWcpCommandResolver.DEFAULT_WCP_COMMAND, null)

    private class Probe(private val dist: Boolean, private val res: Resolution) {
        var distCalls = 0
        var resCalls = 0
        val distPresent: () -> Boolean = { distCalls++; dist }
        val resolution: () -> Resolution = { resCalls++; res }
    }

    /** All inputs set so the verdict is ELIGIBLE, then [tweak] breaks some of them. */
    private data class In(
        var host: FakeHost? = FakeHost(),
        var mode: RtlumeWaveformViewerMode = EMBEDDED_WHEN_AVAILABLE,
        var windows: Boolean = false,
        var darkfield: Boolean = false,
        var dist: Boolean = true,
        var res: Resolution = Resolution(RtlumeWcpCommandResolver.DEFAULT_WCP_COMMAND, null),
    )

    private fun run(i: In, probe: Probe = Probe(i.dist, i.res)): Verdict =
        EmbeddedEligibility.decide(i.host, i.mode, i.windows, i.darkfield, probe.distPresent, probe.resolution)

    // E1
    fun testNoHost() = assertEquals(Verdict.NO_HOST, run(In(host = null)))
    fun testModeExternal() = assertEquals(Verdict.MODE_EXTERNAL, run(In(mode = EXTERNAL)))
    fun testWindows() = assertEquals(Verdict.WINDOWS, run(In(windows = true)))
    fun testDarkfield() = assertEquals(Verdict.DARKFIELD, run(In(darkfield = true)))
    fun testNoDist() = assertEquals(Verdict.NO_DIST, run(In(dist = false)))
    fun testHostUnsupported() = assertEquals(Verdict.HOST_UNSUPPORTED, run(In(host = FakeHost(supported = false))))
    fun testUnreadableConfig() =
        assertEquals(Verdict.UNREADABLE_CONFIG, run(In(res = Resolution(RtlumeWcpCommandResolver.DEFAULT_WCP_COMMAND, "/x/.slang/server.json"))))
    fun testCustomWcpCommand() = assertEquals(Verdict.CUSTOM_WCP_COMMAND, run(In(res = Resolution("mine {}", null))))
    fun testEligible() = assertEquals(Verdict.ELIGIBLE, run(In()))

    // E2: each condition set together with the next one down the chain must return the earlier verdict.
    fun testOrderOfAdjacentConditions() {
        val breakers: List<Pair<Verdict, (In) -> Unit>> = listOf(
            Verdict.NO_HOST to { i -> i.host = null },
            Verdict.MODE_EXTERNAL to { i -> i.mode = EXTERNAL },
            Verdict.WINDOWS to { i -> i.windows = true },
            Verdict.DARKFIELD to { i -> i.darkfield = true },
            Verdict.NO_DIST to { i -> i.dist = false },
            Verdict.HOST_UNSUPPORTED to { i -> i.host = FakeHost(supported = false) },
            Verdict.UNREADABLE_CONFIG to { i -> i.res = Resolution("mine {}", "/x/.slang/server.json") },
            Verdict.CUSTOM_WCP_COMMAND to { i -> i.res = Resolution("mine {}", null) },
        )
        for (k in 0 until breakers.size - 1) {
            val i = In()
            // Later one first: UNREADABLE_CONFIG and CUSTOM_WCP_COMMAND both write [In.res].
            breakers[k + 1].second(i)
            breakers[k].second(i)
            val expected = breakers[k].first
            assertEquals("pair $k", expected, run(i))
        }
    }

    // E3
    fun testNullHostEvaluatesNothing() {
        val probe = Probe(true, defaultRes)
        assertEquals(Verdict.NO_HOST, run(In(host = null), probe))
        assertEquals(0, probe.distCalls)
        assertEquals(0, probe.resCalls)
    }

    fun testWindowsEvaluatesNothing() {
        val host = FakeHost()
        val probe = Probe(true, defaultRes)
        assertEquals(Verdict.WINDOWS, run(In(host = host, windows = true), probe))
        assertEquals(0, probe.distCalls)
        assertEquals(0, probe.resCalls)
        assertEquals(0, host.supportedCalls)
    }

    fun testDarkfieldEvaluatesNothing() {
        val host = FakeHost()
        val probe = Probe(true, defaultRes)
        assertEquals(Verdict.DARKFIELD, run(In(host = host, darkfield = true), probe))
        assertEquals(0, probe.distCalls)
        assertEquals(0, probe.resCalls)
        assertEquals(0, host.supportedCalls)
    }

    fun testExternalModeEvaluatesNothing() {
        val host = FakeHost()
        val probe = Probe(true, defaultRes)
        assertEquals(Verdict.MODE_EXTERNAL, run(In(host = host, mode = EXTERNAL), probe))
        assertEquals(0, probe.distCalls)
        assertEquals(0, probe.resCalls)
        assertEquals(0, host.supportedCalls)
    }

    fun testNoDistSkipsHostAndResolution() {
        val host = FakeHost()
        val probe = Probe(false, defaultRes)
        assertEquals(Verdict.NO_DIST, run(In(host = host, dist = false), probe))
        assertEquals(1, probe.distCalls)
        assertEquals(0, host.supportedCalls)
        assertEquals(0, probe.resCalls)
    }

    fun testHostUnsupportedSkipsResolution() {
        val host = FakeHost(supported = false)
        val probe = Probe(true, defaultRes)
        assertEquals(Verdict.HOST_UNSUPPORTED, run(In(host = host), probe))
        assertEquals(1, host.supportedCalls)
        assertEquals(0, probe.resCalls)
    }

    fun testEligibleResolvesExactlyOnce() {
        val probe = Probe(true, defaultRes)
        assertEquals(Verdict.ELIGIBLE, run(In(), probe))
        assertEquals(1, probe.resCalls)
    }

    fun testCustomCommandResolvesExactlyOnce() {
        val probe = Probe(true, Resolution("mine {}", null))
        assertEquals(Verdict.CUSTOM_WCP_COMMAND, run(In(), probe))
        assertEquals(1, probe.resCalls)
    }

    // E4: the comparison is a verbatim ==.
    fun testWcpCommandDifferingByOneSpaceIsCustom() {
        for (cmd in listOf("surfer  --wcp-initiate {}", "surfer --wcp-initiate {} ", " surfer --wcp-initiate {}", "surfer --wcp-initiate  {}")) {
            assertEquals("[$cmd]", Verdict.CUSTOM_WCP_COMMAND, run(In(res = Resolution(cmd, null))))
        }
    }

    // E5
    fun testIsSupportedThrowingIsHostUnsupported() {
        val probe = Probe(true, defaultRes)
        assertEquals(Verdict.HOST_UNSUPPORTED, run(In(host = FakeHost(throws = true)), probe))
        assertEquals(0, probe.resCalls)
    }

    // H2: cancellation must propagate; a linkage failure of the optional module is just "unsupported".
    fun testIsSupportedThrowingProcessCanceledPropagates() {
        val probe = Probe(true, defaultRes)
        try {
            run(In(host = FakeHost(error = ProcessCanceledException())), probe)
            fail("ProcessCanceledException must propagate out of decide")
        } catch (expected: ProcessCanceledException) {
            // expected
        }
        assertEquals(0, probe.resCalls)
    }

    fun testIsSupportedThrowingCancellationExceptionPropagates() {
        val probe = Probe(true, defaultRes)
        try {
            run(In(host = FakeHost(error = java.util.concurrent.CancellationException("c"))), probe)
            fail("CancellationException must propagate out of decide")
        } catch (expected: java.util.concurrent.CancellationException) {
            // expected
        }
        assertEquals(0, probe.resCalls)
    }

    fun testIsSupportedThrowingNoClassDefFoundIsHostUnsupported() {
        val probe = Probe(true, defaultRes)
        assertEquals(Verdict.HOST_UNSUPPORTED, run(In(host = FakeHost(error = NoClassDefFoundError("com/intellij/ui/jcef/JBCefApp"))), probe))
        assertEquals(0, probe.resCalls)
    }
}
