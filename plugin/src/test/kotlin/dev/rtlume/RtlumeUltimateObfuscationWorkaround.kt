package dev.rtlume

import com.intellij.openapi.application.AccessToken
import com.intellij.testFramework.LoggedErrorProcessor

/**
 * Works around a known JetBrains obfuscation FQCN collision in the
 * 2026.2.x unified IntelliJ IDEA distribution: opening any project (light
 * or heavy fixture) logs a hard test failure from an unrelated
 * `com.intellij.modules.ultimate` post-startup activity (obfuscated class
 * `Z.Z.Z.Z.Z`/similar reused between `product-backend.jar` and the bundled
 * ultimate plugin). It has nothing to do with our plugin - we don't depend
 * on `com.intellij.modules.ultimate` and don't register any startup
 * activities ourselves.
 *
 * Tracked upstream as (no public YouTrack ticket yet; see
 * https://github.com/nise-nabe/armeria-intellij-plugin/issues/467 for the
 * same symptom against IU-262.10315.125 / IU-262.10968.63): "Cannot find
 * suitable constructor" thrown while instantiating a
 * `com.intellij.modules.ultimate` extension during
 * StartupManagerImpl.doRunPostStartupActivities.
 *
 * Shared by both [RtlumePlatformTestCase] (light fixture) and
 * [dev.rtlume.lsp.RtlumeLspIntegrationTest] (heavy fixture, so it hits
 * project-open startup activities too).
 *
 * Remove this workaround once the platform build we target no longer hits
 * this collision (re-check by not installing it for one run of the suite).
 * Re-checked 2026-09-17 after migrating off the deprecated LSP API and
 * fixing the LSP integration test: still needed, same exact message
 * ("Cannot create extension (class=Z.Z.Z.Z.Z) [Plugin: com.intellij.modules.ultimate]")
 * on IU-262.10968.63.
 */
fun installUltimateObfuscationWorkaround(): AccessToken =
    LoggedErrorProcessor.executeWith(UltimateStubErrorProcessor)

private object UltimateStubErrorProcessor : LoggedErrorProcessor() {
    override fun processError(
        category: String,
        message: String,
        details: Array<String>,
        t: Throwable?,
    ): MutableSet<Action> {
        val fullText = message + (t?.stackTraceToString().orEmpty())
        val isKnownUltimateObfuscationClash =
            fullText.contains("com.intellij.modules.ultimate") &&
                fullText.contains("Cannot find suitable constructor")
        if (isKnownUltimateObfuscationClash) return Action.NONE
        return super.processError(category, message, details, t)
    }
}
