package dev.rtlume.run.filelist

/**
 * The result of parsing a slang-dialect `.f` file (PLAN.md §4 M5a spec 2).
 * All paths ([files], [incdirs], [libdirs], [libfiles]) are absolute and
 * normalized - callers never need to know which directory an entry came
 * from.
 */
data class Filelist(
    val files: List<String>,
    val incdirs: List<String>,
    val defines: Map<String, String?>,
    val libdirs: List<String>,
    val libexts: List<String>,
    val libfiles: List<String>,
    val unknownArgs: List<String>,
    val diagnostics: List<FilelistDiagnostic>,
)

/**
 * A problem found while parsing (missing file, include cycle, undefined
 * environment variable, unterminated quote/comment) - collected instead of
 * thrown, so one bad entry doesn't abort parsing the rest of the filelist
 * (M5a spec 2: "循環偵測（報 diagnostic，不無限遞迴）").
 */
data class FilelistDiagnostic(
    val sourceFile: String?,
    val line: Int?,
    val message: String,
)
