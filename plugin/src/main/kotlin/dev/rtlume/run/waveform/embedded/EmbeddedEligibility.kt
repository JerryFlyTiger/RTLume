package dev.rtlume.run.waveform.embedded

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import dev.rtlume.run.waveform.RtlumeWaveformOpener
import dev.rtlume.run.waveform.RtlumeWcpCommandResolver
import dev.rtlume.settings.RtlumeSettings
import dev.rtlume.settings.RtlumeWaveformViewerMode
import java.util.concurrent.CancellationException

/** Decides whether this slang-server start uses the embedded waveform viewer (PLAN.md §4 M32). */
object EmbeddedEligibility {
    private val LOG = Logger.getInstance(EmbeddedEligibility::class.java)

    enum class Verdict { ELIGIBLE, NO_HOST, MODE_EXTERNAL, WINDOWS, DARKFIELD, NO_DIST, HOST_UNSUPPORTED, UNREADABLE_CONFIG, CUSTOM_WCP_COMMAND }

    /** Pure. Checks in the order of the enum's non-ELIGIBLE constants; later inputs are not evaluated once an earlier one decides. */
    fun decide(
        host: EmbeddedWaveformHost?,
        mode: RtlumeWaveformViewerMode,
        isWindows: Boolean,
        darkfield: Boolean,
        distPresent: () -> Boolean,
        resolution: () -> RtlumeWcpCommandResolver.Resolution,
    ): Verdict {
        if (host == null) return Verdict.NO_HOST
        if (mode == RtlumeWaveformViewerMode.EXTERNAL) return Verdict.MODE_EXTERNAL
        if (isWindows) return Verdict.WINDOWS
        if (darkfield) return Verdict.DARKFIELD
        if (!distPresent()) return Verdict.NO_DIST
        // The host lives in another optional module; it must not be able to break slang startup.
        val supported = try {
            host.isSupported()
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkageError) {
            // The usual failure of an optional module: NoClassDefFoundError.
            LOG.warn("EmbeddedWaveformHost.isSupported() failed to link; treating as unsupported", e)
            false
        } catch (e: Exception) {
            LOG.warn("EmbeddedWaveformHost.isSupported() threw; treating as unsupported", e)
            false
        }
        if (!supported) return Verdict.HOST_UNSUPPORTED
        val res = resolution()
        if (res.unreadableConfigFile != null) return Verdict.UNREADABLE_CONFIG
        if (res.wcpCommand != RtlumeWcpCommandResolver.DEFAULT_WCP_COMMAND) return Verdict.CUSTOM_WCP_COMMAND
        return Verdict.ELIGIBLE
    }

    /**
     * Gathers the real inputs. [darkfield]: this slang-server is (or will be) started through darkfield-lsp.
     *
     * Does blocking file I/O (the dist lookup and the three `server.json` layers), so it must not be called on the EDT.
     * May throw when [project] is already disposed; the caller has to handle that.
     */
    fun evaluate(project: Project, darkfield: Boolean): Verdict = evaluateWith(darkfield) { RtlumeWaveformOpener.effectiveWcpCommand(project) }

    /**
     * Same real inputs as [evaluate], but the caller already read the three `server.json` layers and passes the
     * [resolution] in. Still does blocking I/O for the dist lookup.
     */
    fun evaluate(darkfield: Boolean, resolution: RtlumeWcpCommandResolver.Resolution): Verdict = evaluateWith(darkfield) { resolution }

    private fun evaluateWith(darkfield: Boolean, resolution: () -> RtlumeWcpCommandResolver.Resolution): Verdict = decide(
        host = EmbeddedWaveformHost.current(),
        mode = RtlumeSettings.getInstance().waveformViewerMode,
        isWindows = SystemInfo.isWindows,
        darkfield = darkfield,
        distPresent = { SurferDistLocator.current() != null },
        resolution = resolution,
    )
}
