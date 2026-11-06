package dev.rtlume.schematic.view

import dev.rtlume.schematic.DotNodeInfo
import dev.rtlume.schematic.SchematicDot
import dev.rtlume.schematic.YosysSrc
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Where a click on a diagram node goes. [line] and [column] are 0-based.
 * [column] is yosys's UTF-8 byte offset into the line, so it is not usable as an editor column: the caller converts
 * it to a character index with the text of that line, then opens `OpenFileDescriptor(project, file, offset)` at
 * line start + index. The `(line, column)` constructor takes a logical column, where a tab spans several columns.
 */
data class DiagramTarget(val path: Path, val line: Int, val column: Int)

/**
 * Source position of [info], or null when it has no parsable `src`. A relative path is resolved against
 * [workDirectory] (yosys ran there); of several `|`-joined positions the first parsable one is used.
 */
fun diagramTarget(info: DotNodeInfo, workDirectory: Path): DiagramTarget? {
    val loc = YosysSrc.parse(info.src ?: return null) ?: return null
    val path = try {
        workDirectory.resolve(Paths.get(loc.path)).normalize()
    } catch (e: InvalidPathException) {
        return null
    }
    return DiagramTarget(path, loc.startLine - 1, loc.startColumn - 1)
}

/** Hover text: `name : type` for cells and instances, just the name otherwise. */
fun diagramTooltip(info: DotNodeInfo): String {
    val type = info.type ?: return info.name
    return "${info.name} : ${SchematicDot.prettyType(type)}"
}
