package dev.rtlume.lsp

import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.io.IOException

/**
 * Resolves the optional darkfield-lsp launcher (PLAN.md M12 D13): opt-in only.
 * An empty [RtlumeSettings.darkfieldLspPath] means "don't use Darkfield" - it
 * is never looked up on PATH and never bundled, which is why this does not go
 * through [dev.rtlume.exec.RtlumeExecutablePathResolver] (an empty setting
 * there falls through to PATH).
 *
 * Returned paths are canonical (absolute, symlinks resolved): Darkfield on
 * macOS finds its sibling analyzer binary through the directory of argv[0], so
 * passing a symlink would make it look in the symlink's directory instead of
 * the real one.
 */
object RtlumeDarkfieldPathResolver {

    /** Which setting a [Resolution.NotFound] is about. */
    enum class Field { DARKFIELD_LSP, UVM_SRC }

    sealed class Resolution {
        /** Darkfield is not configured (blank darkfield-lsp path, whatever the UVM field says). */
        data object Disabled : Resolution()

        /** [uvmSrcDir] is null when the UVM setting is blank. */
        data class Found(val lspPath: String, val uvmSrcDir: String?) : Resolution()

        data class NotFound(val field: Field, val configuredValue: String) : Resolution()
    }

    fun resolve(): Resolution {
        val settings = RtlumeSettings.getInstance()
        val lspValue = settings.darkfieldLspPath.trim()
        if (lspValue.isEmpty()) return Resolution.Disabled

        val lspFile = File(lspValue)
        if (!lspFile.isFile || !lspFile.canExecute()) return Resolution.NotFound(Field.DARKFIELD_LSP, lspValue)

        val uvmValue = settings.darkfieldUvmSrcPath.trim()
        if (uvmValue.isEmpty()) return Resolution.Found(canonical(lspFile), null)

        val uvmDir = File(uvmValue)
        if (!uvmDir.isDirectory) return Resolution.NotFound(Field.UVM_SRC, uvmValue)
        return Resolution.Found(canonical(lspFile), canonical(uvmDir))
    }

    private fun canonical(file: File): String =
        try {
            file.canonicalPath
        } catch (_: IOException) {
            file.absolutePath
        }
}
