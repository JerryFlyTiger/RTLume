package dev.rtlume.lang

import com.intellij.lang.Language

/**
 * M1: real JFlex-backed lexing (see RtlumeLexer.kt), still a flat PSI
 * (PLAN.md §2: no grammar).
 */
object SystemVerilogLanguage : Language("SystemVerilog")

object VerilogLanguage : Language("Verilog")
