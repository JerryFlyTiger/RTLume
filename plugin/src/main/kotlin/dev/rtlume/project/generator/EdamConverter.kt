package dev.rtlume.project.generator

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Converts a FuseSoC/edalize EDAM (`<name>.eda.yml`) into a [GeneratedFilelist]
 * (PLAN.md §4 M18 G7; rules from `edalize/edatool.py:200-221,468-470,521-530,
 * 601-603`). Pure; every malformed input surfaces as [GeneratedFilelistException].
 */
object EdamConverter {
    fun convert(yaml: String, workRoot: Path): GeneratedFilelist {
        val doc: Any? = try {
            val opts = LoaderOptions()
            // The 3 MiB default is reachable by a large SoC's EDAM. maxAliasesForCollections stays at
            // its default of 50: raising it lets nested aliases in key position hang the parser.
            opts.codePointLimit = 16 * 1024 * 1024
            Yaml(SafeConstructor(opts)).load<Any?>(yaml)
        } catch (e: YAMLException) {
            throw GeneratedFilelistException("EDAM is not valid YAML: ${e.message}", e)
        } catch (e: RuntimeException) {
            // snakeyaml can also throw e.g. ClassCastException / IllegalArgumentException on odd input.
            throw GeneratedFilelistException("EDAM could not be read: ${e.message}", e)
        }
        val top = doc as? Map<*, *> ?: throw GeneratedFilelistException("EDAM top level is not a mapping")

        val incdirs = linkedSetOf<Path>()
        val sources = linkedSetOf<Path>()
        val skipped = linkedSetOf<Path>()
        val defines = linkedMapOf<String, String?>()

        val files = top["files"] ?: emptyList<Any?>()
        if (files !is List<*>) throw GeneratedFilelistException("EDAM 'files' is not a list")
        for ((i, item) in files.withIndex()) {
            val f = item as? Map<*, *> ?: throw GeneratedFilelistException("EDAM files[$i] is not a mapping")
            val name = f["name"] as? String ?: throw GeneratedFilelistException("EDAM files[$i] has no string 'name'")
            if (name.isEmpty()) throw GeneratedFilelistException("EDAM files[$i] has an empty 'name'")
            val path = resolve(workRoot, name)
            // edalize (edatool.py:495-530) decides include files first, regardless of file_type.
            if (f["is_include_file"] == true) {
                val inc = f["include_path"]
                when {
                    inc == null || inc == "" -> incdirs.add(path.parent ?: path)
                    inc is String -> incdirs.add(resolve(workRoot, inc))
                    else -> throw GeneratedFilelistException("EDAM files[$i] 'include_path' is not a string")
                }
                continue
            }
            val type = f["file_type"] as? String
            if (type != null && (type.startsWith("verilogSource") || type.startsWith("systemVerilogSource"))) {
                sources.add(path)
            } else {
                skipped.add(path)
            }
        }

        val params = top["parameters"]
        if (params != null) {
            if (params !is Map<*, *>) throw GeneratedFilelistException("EDAM 'parameters' is not a mapping")
            for ((k, v) in params) {
                val p = v as? Map<*, *> ?: throw GeneratedFilelistException("EDAM parameter '$k' is not a mapping")
                if (p["paramtype"] != "vlogdefine") continue
                val d = p["default"] ?: continue
                if (k.toString().isEmpty()) throw GeneratedFilelistException("EDAM has a vlogdefine parameter with an empty name")
                defines[k.toString()] = when (d) {
                    is Boolean -> if (d) "1" else "0"
                    is Number -> d.toString()
                    is String -> d
                    else -> throw GeneratedFilelistException("EDAM parameter '$k' has unsupported default type")
                }
            }
        }
        return GeneratedFilelist(incdirs.toList(), defines, sources.toList(), skipped.toList())
    }

    private fun resolve(root: Path, raw: String): Path = try {
        val p = root.fileSystem.getPath(raw)
        (if (p.isAbsolute) p else root.resolve(p)).normalize()
    } catch (e: InvalidPathException) {
        throw GeneratedFilelistException("invalid path in EDAM: '$raw'", e)
    }
}
