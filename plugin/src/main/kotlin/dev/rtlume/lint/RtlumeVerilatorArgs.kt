package dev.rtlume.lint

import dev.rtlume.project.defineToFlagToken
import dev.rtlume.run.filelist.Filelist

/**
 * PLAN.md M11 D3: the verilator `--lint-only` argv (without the executable)
 * built from a parsed [Filelist], so the `.f` itself never reaches verilator
 * (slang-dialect flags and cwd-relative paths would break it).
 *
 * Order: fixed flags, then [verilatorFilelistArgs]: `-I`, `-D` (filelist defines, then [personalDefines]),
 * `-y`, `+libext+`, `-v`, files. `unknownArgs` and `diagnostics` are dropped.
 * Every fixed flag exists since verilator 5.002 or earlier (`--timing` is the
 * newest, 5.002).
 */
fun verilatorLintArgs(filelist: Filelist, personalDefines: List<String>): List<String> {
    val args = mutableListOf(
        "--lint-only",
        "-Wall",
        "-Wno-fatal",
        "-Wno-DECLFILENAME",
        "-Wno-MULTITOP",
        "--timing",
    )
    args += verilatorFilelistArgs(filelist, personalDefines)
    return args
}

/**
 * The part of the verilator argv that maps a [Filelist] (PLAN.md M16 D3, split
 * out of [verilatorLintArgs] so the run configuration shares it): `-I`, `-D`
 * (filelist defines, then [personalDefines]), `-y`, `+libext+`, `-v`, files.
 */
fun verilatorFilelistArgs(filelist: Filelist, personalDefines: List<String>): List<String> {
    val args = mutableListOf<String>()
    filelist.incdirs.forEach { args += "-I$it" }
    filelist.defines.forEach { (name, value) ->
        args += defineToFlagToken(if (value == null) name else "$name=$value")
    }
    personalDefines.forEach { args += defineToFlagToken(it) }
    filelist.libdirs.forEach {
        args += "-y"
        args += it
    }
    // One token: `+libext+.v+.sv`. Extensions in Filelist keep their leading dot.
    if (filelist.libexts.isNotEmpty()) args += filelist.libexts.joinToString(separator = "+", prefix = "+libext+")
    filelist.libfiles.forEach {
        args += "-v"
        args += it
    }
    args += filelist.files
    return args
}
