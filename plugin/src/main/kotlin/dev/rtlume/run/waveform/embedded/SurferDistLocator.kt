package dev.rtlume.run.waveform.embedded

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.Logger
import org.jetbrains.annotations.TestOnly
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** Finds the Surfer wasm distribution directory. Each candidate must validate before it is used. */
object SurferDistLocator {

    const val SYSTEM_PROPERTY = "rtlume.surfer.dist"

    private val LOG = Logger.getInstance(SurferDistLocator::class.java)

    @Volatile
    private var lastWarning: String? = null

    @Volatile
    @TestOnly
    var testOverride: Path? = null

    /** The candidate directories in priority order; a blank [systemProperty] contributes nothing. */
    internal fun candidates(testOverride: Path?, systemProperty: String?, pluginDir: Path?): List<Path> = listOfNotNull(
        testOverride,
        systemProperty?.takeIf { it.isNotBlank() }?.let { runCatching { Paths.get(it) }.getOrNull() },
        pluginDir?.resolve("surfer"),
    )

    fun locate(testOverride: Path?, systemProperty: String?, pluginDir: Path?): Path? {
        for (candidate in candidates(testOverride, systemProperty, pluginDir)) {
            validated(candidate)?.let { return it }
        }
        return null
    }

    fun current(): Path? = locate(testOverride, System.getProperty(SYSTEM_PROPERTY), pluginPath())

    /**
     * `<pluginPath>`, derived from this class's own jar location (the plugin layout is
     * `<pluginPath>/lib/<jar>`), the same way as `RtlumeExecutablePathResolver.bundledDirProvider`
     * (dev.rtlume.exec): PluginManagerCore lookups are `@ApiStatus.Internal` and fail `verifyPlugin`.
     */
    private fun pluginPath(): Path? = pluginPathOf(PathManager.getJarPathForClass(SurferDistLocator::class.java))

    internal fun pluginPathOf(jarPath: String?): Path? =
        jarPath?.let {
            Paths.get(it).parent // lib/
                ?.parent // <pluginPath>
        }

    private fun validated(dir: Path): Path? = try {
        if (!Files.isDirectory(dir)) {
            null
        } else {
            val index = dir.resolve("index.html")
            val ok = Files.isRegularFile(index) &&
                Files.isRegularFile(dir.resolve("surfer.js")) &&
                Files.isRegularFile(dir.resolve("surfer_bg.wasm")) &&
                rewritable(dir, index)
            if (ok) dir.toRealPath() else null
        }
    } catch (e: java.io.IOException) {
        null
    }

    /** index.html must contain the marker and survive the rewrite; otherwise the dist is unusable. */
    private fun rewritable(dir: Path, index: Path): Boolean {
        val html = Files.readString(index)
        if (!html.contains(SurferIndexRewriter.HOOK_MARKER)) return false
        val result = SurferIndexRewriter.rewriteChecked(html, "")
        if (result is SurferIndexRewriter.Result.Failed) {
            val message = "Ignoring Surfer dist $dir: index.html cannot be rewritten (${result.reason})"
            if (message != lastWarning) {
                lastWarning = message
                LOG.warn(message)
            }
            return false
        }
        return true
    }
}
