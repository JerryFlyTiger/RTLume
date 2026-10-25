package dev.rtlume.project.generator

import java.nio.file.Path

/**
 * Tool-neutral result of converting Bender / FuseSoC output (PLAN.md §4 M18
 * A 刀). All paths are absolute and normalized; [incdirs] and [sources] are
 * de-duplicated keeping the first occurrence; [defines] keeps insertion order
 * and a later definition of the same name overwrites an earlier one.
 */
data class GeneratedFilelist(
    val incdirs: List<Path>,
    val defines: Map<String, String?>,
    val sources: List<Path>,
    /** Files dropped because of their extension or `file_type` (absolute). */
    val skipped: List<Path>,
)

/** Malformed tool output, or content that cannot be written to a `.f` safely. */
class GeneratedFilelistException(message: String, cause: Throwable? = null) : Exception(message, cause)
