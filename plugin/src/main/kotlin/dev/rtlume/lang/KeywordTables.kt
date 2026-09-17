package dev.rtlume.lang

import com.intellij.psi.tree.IElementType

/**
 * Keyword version tables, source of truth: slang's `LexerFacts.cpp` at tag
 * `v11.0` (2026), fetched from:
 * https://raw.githubusercontent.com/MikePopoloski/slang/v11.0/source/parsing/LexerFacts.cpp
 *
 * `allKeywords[version]` there is cumulative: each version's table is the
 * previous version's table plus a "new in this version" delta. We mirror
 * that shape here as [VERSIONS], indexed by [KeywordVersion.id] (0..8).
 *
 * slang v11.0 confirms 1800-2017 and 1800-2023 add no new keywords over
 * 1800-2012 (matches PLAN.md's sanity-check deltas).
 */
enum class KeywordVersion(val id: Int, val text: String) {
    V1364_1995(0, "1364-1995"),
    V1364_2001_NOCONFIG(1, "1364-2001-noconfig"),
    V1364_2001(2, "1364-2001"),
    V1364_2005(3, "1364-2005"),
    V1800_2005(4, "1800-2005"),
    V1800_2009(5, "1800-2009"),
    V1800_2012(6, "1800-2012"),
    V1800_2017(7, "1800-2017"),
    V1800_2023(8, "1800-2023"),
    ;

    companion object {
        private val byText = entries.associateBy { it.text }
        private val byId = entries.associateBy { it.id }

        /** `` `begin_keywords "..." `` with an unknown version string: caller should keep the current set. */
        fun byText(text: String): KeywordVersion? = byText[text]

        fun byId(id: Int): KeywordVersion = byId.getValue(id)
    }
}

private typealias KW = Pair<String, IElementType>

private val KEYWORDS_1364_1995: Array<KW> = arrayOf(
    "always" to RtlumeTokenTypes.KEYWORD,
    "and" to RtlumeTokenTypes.KEYWORD,
    "assign" to RtlumeTokenTypes.KEYWORD,
    "begin" to RtlumeTokenTypes.KEYWORD_BEGIN,
    "buf" to RtlumeTokenTypes.KEYWORD,
    "bufif0" to RtlumeTokenTypes.KEYWORD,
    "bufif1" to RtlumeTokenTypes.KEYWORD,
    "case" to RtlumeTokenTypes.KEYWORD_CASE,
    "casex" to RtlumeTokenTypes.KEYWORD_CASE,
    "casez" to RtlumeTokenTypes.KEYWORD_CASE,
    "cmos" to RtlumeTokenTypes.KEYWORD,
    "deassign" to RtlumeTokenTypes.KEYWORD,
    "default" to RtlumeTokenTypes.KEYWORD,
    "defparam" to RtlumeTokenTypes.KEYWORD,
    "disable" to RtlumeTokenTypes.KEYWORD,
    "edge" to RtlumeTokenTypes.KEYWORD,
    "else" to RtlumeTokenTypes.KEYWORD,
    "end" to RtlumeTokenTypes.KEYWORD_END,
    "endcase" to RtlumeTokenTypes.KEYWORD_ENDCASE,
    "endfunction" to RtlumeTokenTypes.KEYWORD_ENDFUNCTION,
    "endmodule" to RtlumeTokenTypes.KEYWORD_ENDMODULE,
    "endprimitive" to RtlumeTokenTypes.KEYWORD_ENDPRIMITIVE,
    "endspecify" to RtlumeTokenTypes.KEYWORD_ENDSPECIFY,
    "endtable" to RtlumeTokenTypes.KEYWORD_ENDTABLE,
    "endtask" to RtlumeTokenTypes.KEYWORD_ENDTASK,
    "event" to RtlumeTokenTypes.KEYWORD,
    "for" to RtlumeTokenTypes.KEYWORD,
    "force" to RtlumeTokenTypes.KEYWORD,
    "forever" to RtlumeTokenTypes.KEYWORD,
    "fork" to RtlumeTokenTypes.KEYWORD_FORK,
    "function" to RtlumeTokenTypes.KEYWORD_FUNCTION,
    "highz0" to RtlumeTokenTypes.KEYWORD,
    "highz1" to RtlumeTokenTypes.KEYWORD,
    "if" to RtlumeTokenTypes.KEYWORD,
    // Also listed (redundantly) under NEWKEYWORDS_1364_2001_noconfig in
    // upstream LexerFacts.cpp -- since our maps are cumulative, one entry
    // here already covers every later version too, so we don't repeat it
    // below (review item 5).
    "ifnone" to RtlumeTokenTypes.KEYWORD,
    "initial" to RtlumeTokenTypes.KEYWORD,
    "inout" to RtlumeTokenTypes.KEYWORD,
    "input" to RtlumeTokenTypes.KEYWORD,
    "integer" to RtlumeTokenTypes.KEYWORD,
    "join" to RtlumeTokenTypes.KEYWORD_JOIN,
    "large" to RtlumeTokenTypes.KEYWORD,
    "macromodule" to RtlumeTokenTypes.KEYWORD_MACROMODULE,
    "medium" to RtlumeTokenTypes.KEYWORD,
    "module" to RtlumeTokenTypes.KEYWORD_MODULE,
    "nand" to RtlumeTokenTypes.KEYWORD,
    "negedge" to RtlumeTokenTypes.KEYWORD,
    "nmos" to RtlumeTokenTypes.KEYWORD,
    "nor" to RtlumeTokenTypes.KEYWORD,
    "not" to RtlumeTokenTypes.KEYWORD,
    "notif0" to RtlumeTokenTypes.KEYWORD,
    "notif1" to RtlumeTokenTypes.KEYWORD,
    "or" to RtlumeTokenTypes.KEYWORD,
    "output" to RtlumeTokenTypes.KEYWORD,
    "parameter" to RtlumeTokenTypes.KEYWORD,
    "pmos" to RtlumeTokenTypes.KEYWORD,
    "posedge" to RtlumeTokenTypes.KEYWORD,
    "primitive" to RtlumeTokenTypes.KEYWORD_PRIMITIVE,
    "pull0" to RtlumeTokenTypes.KEYWORD,
    "pull1" to RtlumeTokenTypes.KEYWORD,
    "pulldown" to RtlumeTokenTypes.KEYWORD,
    "pullup" to RtlumeTokenTypes.KEYWORD,
    "rcmos" to RtlumeTokenTypes.KEYWORD,
    "real" to RtlumeTokenTypes.KEYWORD,
    "realtime" to RtlumeTokenTypes.KEYWORD,
    "reg" to RtlumeTokenTypes.KEYWORD,
    "release" to RtlumeTokenTypes.KEYWORD,
    "repeat" to RtlumeTokenTypes.KEYWORD,
    "rnmos" to RtlumeTokenTypes.KEYWORD,
    "rpmos" to RtlumeTokenTypes.KEYWORD,
    "rtran" to RtlumeTokenTypes.KEYWORD,
    "rtranif0" to RtlumeTokenTypes.KEYWORD,
    "rtranif1" to RtlumeTokenTypes.KEYWORD,
    "scalared" to RtlumeTokenTypes.KEYWORD,
    "small" to RtlumeTokenTypes.KEYWORD,
    "specify" to RtlumeTokenTypes.KEYWORD_SPECIFY,
    "specparam" to RtlumeTokenTypes.KEYWORD,
    "strong0" to RtlumeTokenTypes.KEYWORD,
    "strong1" to RtlumeTokenTypes.KEYWORD,
    "supply0" to RtlumeTokenTypes.KEYWORD,
    "supply1" to RtlumeTokenTypes.KEYWORD,
    "table" to RtlumeTokenTypes.KEYWORD_TABLE,
    "task" to RtlumeTokenTypes.KEYWORD_TASK,
    "time" to RtlumeTokenTypes.KEYWORD,
    "tran" to RtlumeTokenTypes.KEYWORD,
    "tranif0" to RtlumeTokenTypes.KEYWORD,
    "tranif1" to RtlumeTokenTypes.KEYWORD,
    "tri" to RtlumeTokenTypes.KEYWORD,
    "tri0" to RtlumeTokenTypes.KEYWORD,
    "tri1" to RtlumeTokenTypes.KEYWORD,
    "triand" to RtlumeTokenTypes.KEYWORD,
    "trior" to RtlumeTokenTypes.KEYWORD,
    "trireg" to RtlumeTokenTypes.KEYWORD,
    "vectored" to RtlumeTokenTypes.KEYWORD,
    "wait" to RtlumeTokenTypes.KEYWORD,
    "wand" to RtlumeTokenTypes.KEYWORD,
    "weak0" to RtlumeTokenTypes.KEYWORD,
    "weak1" to RtlumeTokenTypes.KEYWORD,
    "while" to RtlumeTokenTypes.KEYWORD,
    "wire" to RtlumeTokenTypes.KEYWORD,
    "wor" to RtlumeTokenTypes.KEYWORD,
    "xor" to RtlumeTokenTypes.KEYWORD,
    "xnor" to RtlumeTokenTypes.KEYWORD,
)

private val NEW_1364_2001_NOCONFIG: Array<KW> = arrayOf(
    "automatic" to RtlumeTokenTypes.KEYWORD,
    "endgenerate" to RtlumeTokenTypes.KEYWORD_ENDGENERATE,
    "generate" to RtlumeTokenTypes.KEYWORD_GENERATE,
    "genvar" to RtlumeTokenTypes.KEYWORD,
    "localparam" to RtlumeTokenTypes.KEYWORD,
    "noshowcancelled" to RtlumeTokenTypes.KEYWORD,
    "pulsestyle_ondetect" to RtlumeTokenTypes.KEYWORD,
    "pulsestyle_onevent" to RtlumeTokenTypes.KEYWORD,
    "showcancelled" to RtlumeTokenTypes.KEYWORD,
    "signed" to RtlumeTokenTypes.KEYWORD,
    "unsigned" to RtlumeTokenTypes.KEYWORD,
)

private val NEW_1364_2001: Array<KW> = arrayOf(
    "cell" to RtlumeTokenTypes.KEYWORD,
    "config" to RtlumeTokenTypes.KEYWORD_CONFIG,
    "design" to RtlumeTokenTypes.KEYWORD,
    "endconfig" to RtlumeTokenTypes.KEYWORD_ENDCONFIG,
    "incdir" to RtlumeTokenTypes.KEYWORD,
    "include" to RtlumeTokenTypes.KEYWORD,
    "instance" to RtlumeTokenTypes.KEYWORD,
    "liblist" to RtlumeTokenTypes.KEYWORD,
    "library" to RtlumeTokenTypes.KEYWORD,
    "use" to RtlumeTokenTypes.KEYWORD,
)

private val NEW_1364_2005: Array<KW> = arrayOf(
    "uwire" to RtlumeTokenTypes.KEYWORD,
)

private val NEW_1800_2005: Array<KW> = arrayOf(
    "alias" to RtlumeTokenTypes.KEYWORD,
    "always_comb" to RtlumeTokenTypes.KEYWORD,
    "always_ff" to RtlumeTokenTypes.KEYWORD,
    "always_latch" to RtlumeTokenTypes.KEYWORD,
    "assert" to RtlumeTokenTypes.KEYWORD,
    "assume" to RtlumeTokenTypes.KEYWORD,
    "before" to RtlumeTokenTypes.KEYWORD,
    "bind" to RtlumeTokenTypes.KEYWORD,
    "bins" to RtlumeTokenTypes.KEYWORD,
    "binsof" to RtlumeTokenTypes.KEYWORD,
    "bit" to RtlumeTokenTypes.KEYWORD,
    "break" to RtlumeTokenTypes.KEYWORD,
    "byte" to RtlumeTokenTypes.KEYWORD,
    "chandle" to RtlumeTokenTypes.KEYWORD,
    "class" to RtlumeTokenTypes.KEYWORD_CLASS,
    "clocking" to RtlumeTokenTypes.KEYWORD_CLOCKING,
    "const" to RtlumeTokenTypes.KEYWORD,
    "constraint" to RtlumeTokenTypes.KEYWORD,
    "context" to RtlumeTokenTypes.KEYWORD,
    "continue" to RtlumeTokenTypes.KEYWORD,
    "cover" to RtlumeTokenTypes.KEYWORD,
    "covergroup" to RtlumeTokenTypes.KEYWORD_COVERGROUP,
    "coverpoint" to RtlumeTokenTypes.KEYWORD,
    "cross" to RtlumeTokenTypes.KEYWORD,
    "dist" to RtlumeTokenTypes.KEYWORD,
    "do" to RtlumeTokenTypes.KEYWORD,
    "endclass" to RtlumeTokenTypes.KEYWORD_ENDCLASS,
    "endclocking" to RtlumeTokenTypes.KEYWORD_ENDCLOCKING,
    "endgroup" to RtlumeTokenTypes.KEYWORD_ENDGROUP,
    "endinterface" to RtlumeTokenTypes.KEYWORD_ENDINTERFACE,
    "endpackage" to RtlumeTokenTypes.KEYWORD_ENDPACKAGE,
    "endprogram" to RtlumeTokenTypes.KEYWORD_ENDPROGRAM,
    "endproperty" to RtlumeTokenTypes.KEYWORD_ENDPROPERTY,
    "endsequence" to RtlumeTokenTypes.KEYWORD_ENDSEQUENCE,
    "enum" to RtlumeTokenTypes.KEYWORD,
    "expect" to RtlumeTokenTypes.KEYWORD,
    "export" to RtlumeTokenTypes.KEYWORD,
    "extends" to RtlumeTokenTypes.KEYWORD,
    "extern" to RtlumeTokenTypes.KEYWORD,
    "final" to RtlumeTokenTypes.KEYWORD,
    "first_match" to RtlumeTokenTypes.KEYWORD,
    "foreach" to RtlumeTokenTypes.KEYWORD,
    "forkjoin" to RtlumeTokenTypes.KEYWORD,
    "iff" to RtlumeTokenTypes.KEYWORD,
    "ignore_bins" to RtlumeTokenTypes.KEYWORD,
    "illegal_bins" to RtlumeTokenTypes.KEYWORD,
    "import" to RtlumeTokenTypes.KEYWORD,
    "inside" to RtlumeTokenTypes.KEYWORD,
    "int" to RtlumeTokenTypes.KEYWORD,
    "interface" to RtlumeTokenTypes.KEYWORD_INTERFACE,
    "intersect" to RtlumeTokenTypes.KEYWORD,
    "join_any" to RtlumeTokenTypes.KEYWORD_JOIN,
    "join_none" to RtlumeTokenTypes.KEYWORD_JOIN,
    "local" to RtlumeTokenTypes.KEYWORD,
    "logic" to RtlumeTokenTypes.KEYWORD,
    "longint" to RtlumeTokenTypes.KEYWORD,
    "matches" to RtlumeTokenTypes.KEYWORD,
    "modport" to RtlumeTokenTypes.KEYWORD,
    "new" to RtlumeTokenTypes.KEYWORD,
    "null" to RtlumeTokenTypes.KEYWORD,
    "package" to RtlumeTokenTypes.KEYWORD_PACKAGE,
    "packed" to RtlumeTokenTypes.KEYWORD,
    "priority" to RtlumeTokenTypes.KEYWORD,
    "program" to RtlumeTokenTypes.KEYWORD_PROGRAM,
    "property" to RtlumeTokenTypes.KEYWORD_PROPERTY,
    "protected" to RtlumeTokenTypes.KEYWORD,
    "pure" to RtlumeTokenTypes.KEYWORD,
    "rand" to RtlumeTokenTypes.KEYWORD,
    "randc" to RtlumeTokenTypes.KEYWORD,
    "randcase" to RtlumeTokenTypes.KEYWORD_CASE,
    "randsequence" to RtlumeTokenTypes.KEYWORD,
    "ref" to RtlumeTokenTypes.KEYWORD,
    "return" to RtlumeTokenTypes.KEYWORD,
    "sequence" to RtlumeTokenTypes.KEYWORD_SEQUENCE,
    "shortint" to RtlumeTokenTypes.KEYWORD,
    "shortreal" to RtlumeTokenTypes.KEYWORD,
    "solve" to RtlumeTokenTypes.KEYWORD,
    "static" to RtlumeTokenTypes.KEYWORD,
    "string" to RtlumeTokenTypes.KEYWORD,
    "struct" to RtlumeTokenTypes.KEYWORD,
    "super" to RtlumeTokenTypes.KEYWORD,
    "tagged" to RtlumeTokenTypes.KEYWORD,
    "this" to RtlumeTokenTypes.KEYWORD,
    "throughout" to RtlumeTokenTypes.KEYWORD,
    "timeprecision" to RtlumeTokenTypes.KEYWORD,
    "timeunit" to RtlumeTokenTypes.KEYWORD,
    "type" to RtlumeTokenTypes.KEYWORD,
    "typedef" to RtlumeTokenTypes.KEYWORD,
    "union" to RtlumeTokenTypes.KEYWORD,
    "unique" to RtlumeTokenTypes.KEYWORD,
    "var" to RtlumeTokenTypes.KEYWORD,
    "virtual" to RtlumeTokenTypes.KEYWORD,
    "void" to RtlumeTokenTypes.KEYWORD,
    "wait_order" to RtlumeTokenTypes.KEYWORD,
    "wildcard" to RtlumeTokenTypes.KEYWORD,
    "with" to RtlumeTokenTypes.KEYWORD,
    "within" to RtlumeTokenTypes.KEYWORD,
)

private val NEW_1800_2009: Array<KW> = arrayOf(
    "accept_on" to RtlumeTokenTypes.KEYWORD,
    "checker" to RtlumeTokenTypes.KEYWORD_CHECKER,
    "endchecker" to RtlumeTokenTypes.KEYWORD_ENDCHECKER,
    "eventually" to RtlumeTokenTypes.KEYWORD,
    "global" to RtlumeTokenTypes.KEYWORD,
    "implies" to RtlumeTokenTypes.KEYWORD,
    "let" to RtlumeTokenTypes.KEYWORD,
    "nexttime" to RtlumeTokenTypes.KEYWORD,
    "reject_on" to RtlumeTokenTypes.KEYWORD,
    "restrict" to RtlumeTokenTypes.KEYWORD,
    "s_always" to RtlumeTokenTypes.KEYWORD,
    "s_eventually" to RtlumeTokenTypes.KEYWORD,
    "s_nexttime" to RtlumeTokenTypes.KEYWORD,
    "s_until" to RtlumeTokenTypes.KEYWORD,
    "s_until_with" to RtlumeTokenTypes.KEYWORD,
    "strong" to RtlumeTokenTypes.KEYWORD,
    "sync_accept_on" to RtlumeTokenTypes.KEYWORD,
    "sync_reject_on" to RtlumeTokenTypes.KEYWORD,
    "unique0" to RtlumeTokenTypes.KEYWORD,
    "until" to RtlumeTokenTypes.KEYWORD,
    "until_with" to RtlumeTokenTypes.KEYWORD,
    "untyped" to RtlumeTokenTypes.KEYWORD,
    "weak" to RtlumeTokenTypes.KEYWORD,
)

private val NEW_1800_2012: Array<KW> = arrayOf(
    "implements" to RtlumeTokenTypes.KEYWORD,
    "interconnect" to RtlumeTokenTypes.KEYWORD,
    "nettype" to RtlumeTokenTypes.KEYWORD,
    "soft" to RtlumeTokenTypes.KEYWORD,
)

/** Cumulative keyword maps, one per [KeywordVersion], indexed by `id`. */
private val VERSIONS: Array<Map<String, IElementType>> = run {
    val v1995 = KEYWORDS_1364_1995.toMap()
    val vNoConfig = v1995 + NEW_1364_2001_NOCONFIG
    val v2001 = vNoConfig + NEW_1364_2001
    val v2005verilog = v2001 + NEW_1364_2005
    val v2005sv = v2005verilog + NEW_1800_2005
    val v2009 = v2005sv + NEW_1800_2009
    val v2012 = v2009 + NEW_1800_2012
    val v2017 = v2012 // no new keywords
    val v2023 = v2012 // no new keywords
    arrayOf(v1995, vNoConfig, v2001, v2005verilog, v2005sv, v2009, v2012, v2017, v2023)
}

object RtlumeKeywords {
    /** Default active version for `.v`/`.vh` files. */
    const val VERILOG_DEFAULT: Int = 3 // 1364-2005

    /** Default active version for `.sv`/`.svh` files. */
    const val SYSTEM_VERILOG_DEFAULT: Int = 8 // 1800-2023

    @JvmStatic
    fun lookup(versionId: Int, text: CharSequence): IElementType? = VERSIONS[versionId][text.toString()]

    @JvmStatic
    fun versionByDirectiveArgument(text: String): KeywordVersion? = KeywordVersion.byText(text)
}
