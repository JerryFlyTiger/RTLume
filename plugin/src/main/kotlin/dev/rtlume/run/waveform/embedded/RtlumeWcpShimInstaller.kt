package dev.rtlume.run.waveform.embedded

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.util.SystemInfo
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Writes the WCP shim script (a POSIX sh `surfer`) under the IDE system dir, so a slang-server started by RTLume can
 * have it first on PATH.
 */
object RtlumeWcpShimInstaller {
    const val RESOURCE = "/rtlume/wcp-shim/surfer"
    const val SHIM_NAME = "surfer"

    private val LOG = Logger.getInstance(RtlumeWcpShimInstaller::class.java)
    private val PERMS = PosixFilePermissions.fromString("rwxr-xr-x")

    /** The directory to prepend to slang-server's PATH, or null when the shim cannot be used.
     * I/O failures (IOException, UnsupportedOperationException, SecurityException) return null instead of throwing.
     */
    @Synchronized
    fun install(
        baseDir: Path? = null,
        isWindows: Boolean = SystemInfo.isWindows,
    ): Path? {
        if (isWindows) {
            LOG.info("WCP shim is not used on Windows")
            return null
        }
        var tmp: Path? = null
        var dir: Path? = baseDir
        try {
            val base = baseDir ?: PathManager.getSystemDir().resolve("rtlume").resolve("wcp-shim")
            dir = base
            if (base.toString().contains(File.pathSeparator)) {
                LOG.warn("WCP shim directory contains '${File.pathSeparator}', cannot be put on PATH: $base")
                return null
            }
            val content = RtlumeWcpShimInstaller::class.java.getResourceAsStream(RESOURCE)?.use { it.readAllBytes() }
            if (content == null) {
                LOG.warn("WCP shim resource not found: $RESOURCE")
                return null
            }
            Files.createDirectories(base)
            val shim = base.resolve(SHIM_NAME)
            val same = try {
                Files.isRegularFile(shim) && Files.readAllBytes(shim).contentEquals(content)
            } catch (_: IOException) {
                false
            }
            if (same) {
                if (Files.getPosixFilePermissions(shim) != PERMS) Files.setPosixFilePermissions(shim, PERMS)
            } else {
                val t = Files.createTempFile(base, ".surfer-", ".tmp")
                tmp = t
                Files.write(t, content)
                Files.setPosixFilePermissions(t, PERMS)
                try {
                    Files.move(t, shim, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(t, shim, StandardCopyOption.REPLACE_EXISTING)
                }
                tmp = null
            }
            if (!Files.isExecutable(shim)) {
                LOG.warn("WCP shim is not executable: $shim")
                return null
            }
            return base
        } catch (e: IOException) {
            LOG.warn("WCP shim install failed in $dir", e)
            return null
        } catch (e: UnsupportedOperationException) {
            LOG.warn("WCP shim install failed in $dir", e)
            return null
        } catch (e: SecurityException) {
            LOG.warn("WCP shim install failed in $dir", e)
            return null
        } finally {
            tmp?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }
}
