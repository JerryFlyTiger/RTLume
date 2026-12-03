package dev.rtlume.run.waveform

import dev.rtlume.run.waveform.RtlumeWaveformOpener.FallbackChoice
import com.intellij.openapi.progress.ProcessCanceledException
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Path
import java.util.concurrent.CancellationException

/** M33 S2b2: the pure fallback order (external viewer, `surfer <file>`, system default). */
class RtlumeWaveformFallbackChoiceTest {
    private class Recorder(private val answer: String?) {
        val calls = mutableListOf<Pair<String, Path?>>()
        val resolver: (String, Path?) -> String? = { cmd, root ->
            calls.add(cmd to root)
            answer
        }
    }

    private fun res(cmd: String, unreadable: String? = null) = RtlumeWcpCommandResolver.Resolution(cmd, unreadable)

    private fun choose(
        external: String,
        resolution: RtlumeWcpCommandResolver.Resolution?,
        r: Recorder,
        root: Path? = null,
    ): FallbackChoice =
        RtlumeWaveformOpener.chooseFallback(external, resolution, root, r.resolver)

    @Test
    fun f1ExternalViewerWinsAndResolverIsNotAsked() {
        val r = Recorder("/opt/surfer")
        assertEquals(FallbackChoice.External("/x/gtkwave"), choose("/x/gtkwave", res("surfer --wcp-initiate {}"), r))
        assertEquals(emptyList<Any>(), r.calls)
    }

    @Test
    fun f2SurferFound() {
        val r = Recorder("/opt/surfer")
        assertEquals(FallbackChoice.Surfer("/opt/surfer"), choose("", res("surfer --wcp-initiate {}"), r))
    }

    @Test
    fun f3SurferNotFound() {
        assertEquals(FallbackChoice.SystemDefault, choose("", res("surfer --wcp-initiate {}"), Recorder(null)))
    }

    @Test
    fun f4AbsolutePathSurferPassesWholeCommandToResolver() {
        val r = Recorder("/opt/bin/surfer")
        val cmd = "/opt/bin/surfer --wcp-initiate {}"
        val root = Path.of("/proj")
        assertEquals(FallbackChoice.Surfer("/opt/bin/surfer"), choose("", res(cmd), r, root))
        assertEquals(listOf<Pair<String, Path?>>(cmd to root), r.calls)
    }

    @Test
    fun f5OtherViewerSkipsResolver() {
        val r = Recorder("/x")
        assertEquals(FallbackChoice.SystemDefault, choose("", res("gtkwave-wcp {}"), r))
        assertEquals(emptyList<Any>(), r.calls)
    }

    @Test
    fun f6SurferPrefixedNameIsNotSurfer() {
        assertEquals(FallbackChoice.SystemDefault, choose("", res("surfer-nightly --wcp-initiate {}"), Recorder("/x")))
    }

    @Test
    fun f7NameEndingInSurferIsNotSurfer() {
        assertEquals(FallbackChoice.SystemDefault, choose("", res("/x/notsurfer {}"), Recorder("/x")))
    }

    @Test
    fun f8UnreadableConfigSkipsSurferLayer() {
        val r = Recorder("/x")
        assertEquals(FallbackChoice.SystemDefault, choose("", res("surfer --wcp-initiate {}", unreadable = "a.json"), r))
        assertEquals(emptyList<Any>(), r.calls)
    }

    @Test
    fun f9NullResolution() {
        val r = Recorder("/x")
        assertEquals(FallbackChoice.SystemDefault, choose("", null, r))
        assertEquals(emptyList<Any>(), r.calls)
    }

    @Test
    fun f10BlankExternalPathCountsAsEmpty() {
        assertEquals(FallbackChoice.Surfer("/opt/surfer"), choose("   ", res("surfer --wcp-initiate {}"), Recorder("/opt/surfer")))
    }

    @Test
    fun f11BracesAreNotChecked() {
        assertEquals(FallbackChoice.Surfer("/opt/surfer"), choose("", res("surfer {0}"), Recorder("/opt/surfer")))
    }

    @Test
    fun f12EmptyCommand() {
        val r = Recorder("/x")
        assertEquals(FallbackChoice.SystemDefault, choose("", res(""), r))
        assertEquals(emptyList<Any>(), r.calls)
    }

    private val throwing: (Throwable) -> (String, Path?) -> String? = { t -> { _, _ -> throw t } }

    @Test
    fun f13ResolverFailureCountsAsNotFound() {
        // Both a checked and an unchecked failure: narrowing the catch to either one alone must turn this red.
        for (failure in listOf(java.io.IOException("lookup failed (test)"), IllegalStateException("lookup failed (test)"))) {
            assertEquals(
                failure.javaClass.simpleName,
                FallbackChoice.SystemDefault,
                RtlumeWaveformOpener.chooseFallback("", res("surfer --wcp-initiate {}"), null, throwing(failure)),
            )
        }
    }

    @Test
    fun f14ResolverCancellationPropagates() {
        try {
            RtlumeWaveformOpener.chooseFallback("", res("surfer --wcp-initiate {}"), null, throwing(ProcessCanceledException()))
            fail("expected ProcessCanceledException")
        } catch (_: ProcessCanceledException) {
        }
    }

    @Test
    fun f15ResolverCancellationExceptionPropagates() {
        try {
            RtlumeWaveformOpener.chooseFallback("", res("surfer --wcp-initiate {}"), null, throwing(CancellationException("cancelled (test)")))
            fail("expected CancellationException")
        } catch (_: CancellationException) {
        }
    }
}
