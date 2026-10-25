package dev.rtlume.project.generator

import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Converts `bender script flist-plus` stdout (format: `bender/src/script_fmt/
 * flist-plus.tera`) into a [GeneratedFilelist]. Pure; never touches the disk.
 */
object BenderFlistConverter {
    // bender/src/sess.rs:454-472: only these extensions are Verilog/SystemVerilog sources.
    private val SOURCE_EXTENSIONS = setOf("sv", "v", "vp")

    fun convert(stdout: String, root: Path): GeneratedFilelist {
        val incdirs = linkedSetOf<Path>()
        val defines = linkedMapOf<String, String?>()
        val sources = linkedSetOf<Path>()
        val skipped = linkedSetOf<Path>()

        for (rawLine in stdout.split('\n')) {
            val line = rawLine.removeSuffix("\r")
            if (line.isBlank() || line.startsWith("//")) continue
            when {
                line.startsWith("+incdir+") -> {
                    // Whole remainder: the path may itself contain '+'.
                    val p = line.removePrefix("+incdir+")
                    if (p.isEmpty()) throw GeneratedFilelistException("empty +incdir+ line: '$line'")
                    incdirs.add(resolve(root, p))
                }
                line.startsWith("+define+") -> {
                    val d = line.removePrefix("+define+")
                    val eq = d.indexOf('=')
                    val name = if (eq < 0) d else d.substring(0, eq)
                    if (name.isEmpty()) throw GeneratedFilelistException("empty define name: '$line'")
                    defines[name] = if (eq < 0) null else d.substring(eq + 1)
                }
                line.startsWith("+") -> throw GeneratedFilelistException("unsupported Bender output line: '$line'")
                else -> {
                    val p = resolve(root, line)
                    val name = p.fileName?.toString() ?: ""
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext in SOURCE_EXTENSIONS) sources.add(p) else skipped.add(p)
                }
            }
        }
        return GeneratedFilelist(incdirs.toList(), defines, sources.toList(), skipped.toList())
    }

    private fun resolve(root: Path, raw: String): Path = try {
        val p = root.fileSystem.getPath(raw)
        (if (p.isAbsolute) p else root.resolve(p)).normalize()
    } catch (e: InvalidPathException) {
        throw GeneratedFilelistException("invalid path in Bender output: '$raw'", e)
    }
}
