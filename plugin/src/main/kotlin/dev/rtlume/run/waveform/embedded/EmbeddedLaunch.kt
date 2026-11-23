package dev.rtlume.run.waveform.embedded

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import org.jetbrains.annotations.TestOnly
import java.io.File
import java.nio.file.Path
import java.util.concurrent.CancellationException

/**
 * Decides, at slang-server start, whether this run uses the embedded waveform viewer, and prepares the launch
 * (PLAN.md §4 M32). Order matters: eligibility, then shim install, then `prepareLaunch()` last, so a bridge
 * in state ELIGIBLE always means the shim is already installed.
 */
object EmbeddedLaunch {
    const val ENV_ATTACH_URL = "RTLUME_WCP_ATTACH_URL"
    const val ENV_TOKEN = "RTLUME_WCP_TOKEN"
    const val ENV_SHIM_DIR = "RTLUME_WCP_SHIM_DIR"

    private val LOG = Logger.getInstance(EmbeddedLaunch::class.java)

    /** toString() must not print the token. */
    class Env(val shimDir: String, val attachUrl: String, val token: String) {
        override fun toString() = "Env(shimDir=$shimDir, attachUrl=<redacted>, token=<redacted>)"
    }

    @Volatile
    @TestOnly
    var testLaunchSource: ((Project) -> WcpBridge.Launch?)? = null

    @Volatile
    @TestOnly
    var testShimDirSource: (() -> Path?)? = null

    @Volatile
    @TestOnly
    var testBridgeSource: ((Project) -> WcpBridge?)? = null

    /**
     * Decides whether this slang-server start uses the embedded viewer, and prepares it. Does not throw, except for
     * cancellation-type exceptions (which are rethrown). Makes no assumption about the calling thread.
     */
    fun prepare(project: Project, darkfield: Boolean): Env? {
        try {
            if (project.isDisposed) return null
            val verdict = EmbeddedEligibility.evaluate(project, darkfield)
            if (verdict != EmbeddedEligibility.Verdict.ELIGIBLE) {
                clear(project)
                // No EP is the normal case: stay quiet, but a stale launch must still go (the opener reads the bridge state).
                if (verdict == EmbeddedEligibility.Verdict.NO_HOST) return null
                LOG.info("Embedded waveform viewer not used for this slang-server start: $verdict")
                return null
            }
            val shimSource = testShimDirSource
            val shimDir = if (shimSource != null) shimSource() else RtlumeWcpShimInstaller.install()
            if (shimDir == null) {
                clear(project)
                LOG.info("Embedded waveform viewer not used for this slang-server start: WCP shim directory unavailable")
                return null
            }
            val launchSource = testLaunchSource
            val bridgeSource = testBridgeSource
            val launch = if (launchSource != null) {
                launchSource(project)
            } else if (bridgeSource != null) {
                bridgeSource(project)?.prepareLaunch()
            } else {
                RtlumeWcpBridgeService.getInstance(project).bridge.prepareLaunch()
            }
            if (launch == null) {
                clear(project)
                LOG.info("Embedded waveform viewer not used for this slang-server start: no launch could be prepared")
                return null
            }
            LOG.info(
                "Embedded waveform viewer used for this slang-server start; WCP shim dir: $shimDir " +
                    "(a short-lived process named 'surfer' in ps is the shim)",
            )
            return Env(shimDir.toString(), launch.attachUrl, launch.token)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.warn("Embedded waveform viewer preparation failed; starting slang-server without it", e)
            bestEffortClear(project)
            return null
        } catch (e: LinkageError) {
            LOG.warn("Embedded waveform viewer preparation failed to link; starting slang-server without it", e)
            bestEffortClear(project)
            return null
        }
    }

    /** Adds the four variables. Call after every other environment setting on [commandLine]. */
    fun applyTo(commandLine: GeneralCommandLine, env: Env) {
        val base = commandLine.effectiveEnvironment["PATH"]
        commandLine.environment["PATH"] = if (base.isNullOrEmpty()) env.shimDir else env.shimDir + File.pathSeparator + base
        commandLine.environment[ENV_ATTACH_URL] = env.attachUrl
        commandLine.environment[ENV_TOKEN] = env.token
        commandLine.environment[ENV_SHIM_DIR] = env.shimDir
    }

    /** Does not create the service: an empty EP must not cause one to be built. */
    private fun clear(project: Project) {
        val bridgeSource = testBridgeSource
        if (bridgeSource != null) {
            bridgeSource(project)?.clearLaunch()
        } else {
            project.getServiceIfCreated(RtlumeWcpBridgeService::class.java)?.bridge?.clearLaunch()
        }
    }

    private fun bestEffortClear(project: Project) {
        try {
            clear(project)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.warn("clearLaunch failed", e)
        }
    }
}
