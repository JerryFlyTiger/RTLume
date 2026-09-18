package dev.rtlume.lsp

import com.intellij.openapi.fileTypes.FileType
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.DefaultFileTypeSpecificInputFilter
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ScalarIndexExtension
import com.intellij.util.io.EnumeratorStringDescriptor
import com.intellij.util.io.KeyDescriptor
import dev.rtlume.lang.RtlumeKeywords
import dev.rtlume.lang.RtlumeLexer
import dev.rtlume.lang.RtlumeTokenTypes
import dev.rtlume.lang.SystemVerilogFileType
import dev.rtlume.lang.VerilogFileType

/**
 * PLAN.md §4 M2 未解決事項 4: a lexer-only (no PSI, PLAN.md §2 PSI 規則) index
 * of two kinds of names other RTLume files may declare, so
 * [RtlumeLspClientDescriptor]'s diagnostics customizer can tell a real typo
 * apart from a name that slang-server simply didn't pull in from another
 * file (`ServerDriver::getDependentTrees` only follows instantiations,
 * `pkg::` names, imports and port types - it never follows a bare `` `define ``
 * or a compilation-unit-scope `typedef`/`parameter`):
 *
 * - `` macro:NAME `` for every `` `define NAME `` directive.
 * - `` unit:NAME `` for every name declared *outside* any design element
 *   (module/macromodule/interface/program/package/class/checker/primitive/
 *   config) by a `typedef ... NAME;` or a `parameter`/`localparam`
 *   declaration list.
 *
 * Both kinds share one [ScalarIndexExtension] (key -> files containing it);
 * the `kind:` prefix keeps them from colliding in the same key space.
 *
 * Known limits (lexer-only, no real parse):
 * - Design-element nesting is tracked with a flat depth counter over the
 *   paired keyword tokens; unbalanced/malformed input can miscount it.
 * - A `parameter`/`localparam` declaration list's name is taken as the last
 *   IDENTIFIER token before the segment's `=` (or before its end, if there
 *   is no `=`) - correct for builtin-keyword types (`int`, `logic`, ...,
 *   which lex as KEYWORD, never IDENTIFIER) and for a user-defined type
 *   name immediately followed by the declared name, but not for exotic
 *   input like a parameterized unpacked-dimension expression that itself
 *   contains an identifier after the declared name.
 * - `extern module ...;` (a forward declaration, no body/`endmodule`) does
 *   not open a design-element scope, so names after it are not
 *   miscounted as nested; this only works because `extern` and a bodiless
 *   `module ... ;` never push a design-open token in the first place.
 * - `` `ifdef ``/`` `ifndef ``/`` `endif `` are not modeled at all: a
 *   `` `define ``/`typedef`/`parameter` name that only exists inside a
 *   disabled conditional branch is indexed anyway.
 * - `` `undef `` is not recognized: `` `define X `` followed later by
 *   `` `undef X `` still leaves `macro:X` in the index.
 * - [DESIGN_OPEN_TO_CLOSE] does not include `function`/`task`; a
 *   `typedef` declared local to a `function`/`task` written directly at
 *   the top level (not inside a module/package/class/...) is miscounted
 *   as `$unit` scope.
 */
object RtlumeUnitScopeIndex : ScalarIndexExtension<String>() {
    val NAME: com.intellij.util.indexing.ID<String, Void> =
        com.intellij.util.indexing.ID.create("dev.rtlume.lsp.RtlumeUnitScopeIndex")

    fun macroKey(name: String): String = "macro:$name"

    fun unitKey(name: String): String = "unit:$name"

    override fun getName(): com.intellij.util.indexing.ID<String, Void> = NAME

    override fun getIndexer(): DataIndexer<String, Void, FileContent> =
        DataIndexer { fileContent ->
            computeIndexKeys(fileContent.contentAsText, fileContent.fileType).associateWith { null }
        }

    override fun getKeyDescriptor(): KeyDescriptor<String> = EnumeratorStringDescriptor.INSTANCE

    override fun getVersion(): Int = 1

    override fun dependsOnFileContent(): Boolean = true

    override fun getInputFilter(): FileBasedIndex.InputFilter =
        DefaultFileTypeSpecificInputFilter(SystemVerilogFileType, VerilogFileType)
}

/** Design-element "open" keyword token -> its matching "end*" token (PLAN.md §4 unit-scope index KDoc above). */
private val DESIGN_OPEN_TO_CLOSE: Map<com.intellij.psi.tree.IElementType, com.intellij.psi.tree.IElementType> = mapOf(
    RtlumeTokenTypes.KEYWORD_MODULE to RtlumeTokenTypes.KEYWORD_ENDMODULE,
    RtlumeTokenTypes.KEYWORD_MACROMODULE to RtlumeTokenTypes.KEYWORD_ENDMODULE,
    RtlumeTokenTypes.KEYWORD_INTERFACE to RtlumeTokenTypes.KEYWORD_ENDINTERFACE,
    RtlumeTokenTypes.KEYWORD_PROGRAM to RtlumeTokenTypes.KEYWORD_ENDPROGRAM,
    RtlumeTokenTypes.KEYWORD_PACKAGE to RtlumeTokenTypes.KEYWORD_ENDPACKAGE,
    RtlumeTokenTypes.KEYWORD_CLASS to RtlumeTokenTypes.KEYWORD_ENDCLASS,
    RtlumeTokenTypes.KEYWORD_CHECKER to RtlumeTokenTypes.KEYWORD_ENDCHECKER,
    RtlumeTokenTypes.KEYWORD_PRIMITIVE to RtlumeTokenTypes.KEYWORD_ENDPRIMITIVE,
    RtlumeTokenTypes.KEYWORD_CONFIG to RtlumeTokenTypes.KEYWORD_ENDCONFIG,
)
private val DESIGN_CLOSE_TOKENS: Set<com.intellij.psi.tree.IElementType> = DESIGN_OPEN_TO_CLOSE.values.toSet()

/**
 * Bracket tokens used only to find a `typedef`/`parameter` statement's own
 * top-level `;`/`,`/`=`. [RtlumeTokenTypes.ASSIGNMENT_PATTERN_START] (`'{`)
 * and [RtlumeTokenTypes.CAST_APOSTROPHE] (`'(`) are their own token kinds
 * (apostrophe + bracket lexes as one token), but each is closed by a plain
 * `}`/`)` - which is already in [BRACKET_CLOSE] - so they must be counted
 * here too, or depth goes negative and a name inside gets mistaken for the
 * statement's own top-level name.
 */
private val BRACKET_OPEN: Set<com.intellij.psi.tree.IElementType> =
    setOf(
        RtlumeTokenTypes.LPAREN,
        RtlumeTokenTypes.LBRACKET,
        RtlumeTokenTypes.LBRACE,
        RtlumeTokenTypes.ASSIGNMENT_PATTERN_START,
        RtlumeTokenTypes.CAST_APOSTROPHE,
    )
private val BRACKET_CLOSE: Set<com.intellij.psi.tree.IElementType> =
    setOf(RtlumeTokenTypes.RPAREN, RtlumeTokenTypes.RBRACKET, RtlumeTokenTypes.RBRACE)

private val IGNORED_TRIVIA: Set<com.intellij.psi.tree.IElementType> =
    setOf(RtlumeTokenTypes.WHITE_SPACE, RtlumeTokenTypes.LINE_COMMENT, RtlumeTokenTypes.BLOCK_COMMENT)

/** Shared by the real index and its unit tests: pure function from source text to index keys. */
fun computeIndexKeys(text: CharSequence, fileType: FileType): Set<String> {
    val lexer = when (fileType) {
        SystemVerilogFileType -> RtlumeLexer(RtlumeKeywords.SYSTEM_VERILOG_DEFAULT)
        VerilogFileType -> RtlumeLexer(RtlumeKeywords.VERILOG_DEFAULT)
        else -> return emptySet()
    }
    lexer.start(text, 0, text.length, 0)

    val keys = mutableSetOf<String>()
    var designDepth = 0

    // `define NAME: the next non-trivia identifier after a `define directive is the macro name.
    var afterDefineDirective = false

    // typedef ... NAME;: tracks the bracket depth typedef started at, and the
    // last identifier seen at that depth since the keyword.
    var inTypedef = false
    var typedefBaseDepth = 0
    var typedefLastIdentifier: String? = null
    var bracketDepth = 0

    // parameter/localparam NAME [= ...] [, NAME [= ...]]*;: same idea, reset per comma-segment.
    var inParamList = false
    var paramBaseDepth = 0
    var paramSegmentLastIdentifierBeforeEquals: String? = null
    var paramSegmentLastIdentifier: String? = null
    var paramSegmentSawEquals = false

    while (true) {
        val type = lexer.tokenType ?: break
        if (type in IGNORED_TRIVIA) {
            lexer.advance()
            continue
        }
        val tokenText = text.subSequence(lexer.tokenStart, lexer.tokenEnd).toString()

        // Design-element nesting (gates whether a typedef/parameter name counts as $unit scope).
        DESIGN_OPEN_TO_CLOSE[type]?.let { designDepth++ }
        if (type in DESIGN_CLOSE_TOKENS) designDepth = maxOf(0, designDepth - 1)

        if (afterDefineDirective) {
            afterDefineDirective = false
            if (type == RtlumeTokenTypes.IDENTIFIER) {
                keys += RtlumeUnitScopeIndex.macroKey(tokenText)
            }
        }
        if (type == RtlumeTokenTypes.DIRECTIVE && tokenText == "`define") {
            afterDefineDirective = true
        }

        if (type == RtlumeTokenTypes.KEYWORD && tokenText == "typedef") {
            inTypedef = true
            typedefBaseDepth = bracketDepth
            typedefLastIdentifier = null
        } else if (inTypedef) {
            if (type in BRACKET_OPEN) {
                bracketDepth++
            } else if (type in BRACKET_CLOSE) {
                bracketDepth = maxOf(0, bracketDepth - 1)
            } else if (bracketDepth == typedefBaseDepth) {
                if (type == RtlumeTokenTypes.IDENTIFIER || type == RtlumeTokenTypes.ESCAPED_IDENTIFIER) {
                    typedefLastIdentifier = tokenText
                } else if (tokenText == ";") {
                    if (designDepth == 0) typedefLastIdentifier?.let { keys += RtlumeUnitScopeIndex.unitKey(it) }
                    inTypedef = false
                }
            }
            lexer.advance()
            continue
        }

        if (type == RtlumeTokenTypes.KEYWORD && (tokenText == "parameter" || tokenText == "localparam")) {
            inParamList = true
            paramBaseDepth = bracketDepth
            paramSegmentLastIdentifierBeforeEquals = null
            paramSegmentLastIdentifier = null
            paramSegmentSawEquals = false
        } else if (inParamList) {
            if (type in BRACKET_OPEN) {
                bracketDepth++
            } else if (type in BRACKET_CLOSE) {
                bracketDepth = maxOf(0, bracketDepth - 1)
            } else if (bracketDepth == paramBaseDepth) {
                when {
                    type == RtlumeTokenTypes.IDENTIFIER || type == RtlumeTokenTypes.ESCAPED_IDENTIFIER -> {
                        paramSegmentLastIdentifier = tokenText
                        if (!paramSegmentSawEquals) paramSegmentLastIdentifierBeforeEquals = tokenText
                    }
                    tokenText == "=" -> paramSegmentSawEquals = true
                    tokenText == "," -> {
                        finishParamSegment(paramSegmentLastIdentifierBeforeEquals, paramSegmentLastIdentifier, designDepth, keys)
                        paramSegmentLastIdentifierBeforeEquals = null
                        paramSegmentLastIdentifier = null
                        paramSegmentSawEquals = false
                    }
                    tokenText == ";" -> {
                        finishParamSegment(paramSegmentLastIdentifierBeforeEquals, paramSegmentLastIdentifier, designDepth, keys)
                        inParamList = false
                    }
                }
            }
            lexer.advance()
            continue
        }

        lexer.advance()
    }
    return keys
}

private fun finishParamSegment(
    lastBeforeEquals: String?,
    lastOverall: String?,
    designDepth: Int,
    keys: MutableSet<String>,
) {
    if (designDepth != 0) return
    val name = lastBeforeEquals ?: lastOverall ?: return
    keys += RtlumeUnitScopeIndex.unitKey(name)
}
