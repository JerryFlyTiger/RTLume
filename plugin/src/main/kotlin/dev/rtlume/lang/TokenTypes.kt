package dev.rtlume.lang

import com.intellij.lang.Language
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet

/**
 * All Verilog/SystemVerilog lexer token types (M1). A single flat set is
 * shared by both languages (the Verilog and SystemVerilog `Language`
 * instances differ only in default keyword version and file extensions),
 * so token types use `Language.ANY` rather than tying them to one of the two.
 */
class RtlumeTokenType(debugName: String) : IElementType(debugName, Language.ANY)

object RtlumeTokenTypes {
    // Trivia
    @JvmField val WHITE_SPACE: IElementType = TokenType.WHITE_SPACE
    @JvmField val BAD_CHARACTER: IElementType = TokenType.BAD_CHARACTER
    @JvmField val LINE_COMMENT: IElementType = RtlumeTokenType("LINE_COMMENT")
    @JvmField val BLOCK_COMMENT: IElementType = RtlumeTokenType("BLOCK_COMMENT")

    // Identifiers
    @JvmField val IDENTIFIER: IElementType = RtlumeTokenType("IDENTIFIER")
    @JvmField val ESCAPED_IDENTIFIER: IElementType = RtlumeTokenType("ESCAPED_IDENTIFIER")
    @JvmField val SYSTEM_IDENTIFIER: IElementType = RtlumeTokenType("SYSTEM_IDENTIFIER")

    // Directives / macros
    @JvmField val DIRECTIVE: IElementType = RtlumeTokenType("DIRECTIVE")
    @JvmField val MACRO_USAGE: IElementType = RtlumeTokenType("MACRO_USAGE")
    @JvmField val MACRO_LINE_CONTINUATION: IElementType = RtlumeTokenType("MACRO_LINE_CONTINUATION")

    // Literals
    @JvmField val NUMBER: IElementType = RtlumeTokenType("NUMBER")
    @JvmField val UNBASED_UNSIZED_LITERAL: IElementType = RtlumeTokenType("UNBASED_UNSIZED_LITERAL")
    @JvmField val BASE_SPECIFIER: IElementType = RtlumeTokenType("BASE_SPECIFIER")
    @JvmField val STRING: IElementType = RtlumeTokenType("STRING")

    // Apostrophe-family punctuation
    @JvmField val ASSIGNMENT_PATTERN_START: IElementType = RtlumeTokenType("ASSIGNMENT_PATTERN_START") // '{
    @JvmField val CAST_APOSTROPHE: IElementType = RtlumeTokenType("CAST_APOSTROPHE") // '(

    // Attributes
    @JvmField val ATTR_START: IElementType = RtlumeTokenType("ATTR_START") // (*
    @JvmField val ATTR_END: IElementType = RtlumeTokenType("ATTR_END") // *)

    // Structural punctuation
    @JvmField val LPAREN: IElementType = RtlumeTokenType("LPAREN")
    @JvmField val RPAREN: IElementType = RtlumeTokenType("RPAREN")
    @JvmField val LBRACKET: IElementType = RtlumeTokenType("LBRACKET")
    @JvmField val RBRACKET: IElementType = RtlumeTokenType("RBRACKET")
    @JvmField val LBRACE: IElementType = RtlumeTokenType("LBRACE")
    @JvmField val RBRACE: IElementType = RtlumeTokenType("RBRACE")

    // Operators (shared bucket; lexed as whole multi-char operators)
    @JvmField val OPERATOR: IElementType = RtlumeTokenType("OPERATOR")

    // Generic keyword bucket (keywords that don't need their own structural type)
    @JvmField val KEYWORD: IElementType = RtlumeTokenType("KEYWORD")

    // Paired structural keywords (brace matching + folding need distinct types)
    @JvmField val KEYWORD_BEGIN: IElementType = RtlumeTokenType("KEYWORD_BEGIN")
    @JvmField val KEYWORD_END: IElementType = RtlumeTokenType("KEYWORD_END")
    @JvmField val KEYWORD_MODULE: IElementType = RtlumeTokenType("KEYWORD_MODULE")
    @JvmField val KEYWORD_MACROMODULE: IElementType = RtlumeTokenType("KEYWORD_MACROMODULE")
    @JvmField val KEYWORD_ENDMODULE: IElementType = RtlumeTokenType("KEYWORD_ENDMODULE")
    @JvmField val KEYWORD_FUNCTION: IElementType = RtlumeTokenType("KEYWORD_FUNCTION")
    @JvmField val KEYWORD_ENDFUNCTION: IElementType = RtlumeTokenType("KEYWORD_ENDFUNCTION")
    @JvmField val KEYWORD_TASK: IElementType = RtlumeTokenType("KEYWORD_TASK")
    @JvmField val KEYWORD_ENDTASK: IElementType = RtlumeTokenType("KEYWORD_ENDTASK")
    @JvmField val KEYWORD_CLASS: IElementType = RtlumeTokenType("KEYWORD_CLASS")
    @JvmField val KEYWORD_ENDCLASS: IElementType = RtlumeTokenType("KEYWORD_ENDCLASS")
    @JvmField val KEYWORD_PACKAGE: IElementType = RtlumeTokenType("KEYWORD_PACKAGE")
    @JvmField val KEYWORD_ENDPACKAGE: IElementType = RtlumeTokenType("KEYWORD_ENDPACKAGE")
    @JvmField val KEYWORD_INTERFACE: IElementType = RtlumeTokenType("KEYWORD_INTERFACE")
    @JvmField val KEYWORD_ENDINTERFACE: IElementType = RtlumeTokenType("KEYWORD_ENDINTERFACE")
    @JvmField val KEYWORD_PROGRAM: IElementType = RtlumeTokenType("KEYWORD_PROGRAM")
    @JvmField val KEYWORD_ENDPROGRAM: IElementType = RtlumeTokenType("KEYWORD_ENDPROGRAM")
    @JvmField val KEYWORD_GENERATE: IElementType = RtlumeTokenType("KEYWORD_GENERATE")
    @JvmField val KEYWORD_ENDGENERATE: IElementType = RtlumeTokenType("KEYWORD_ENDGENERATE")
    @JvmField val KEYWORD_CASE: IElementType = RtlumeTokenType("KEYWORD_CASE") // case/casex/casez/randcase
    @JvmField val KEYWORD_ENDCASE: IElementType = RtlumeTokenType("KEYWORD_ENDCASE")
    @JvmField val KEYWORD_FORK: IElementType = RtlumeTokenType("KEYWORD_FORK")
    @JvmField val KEYWORD_JOIN: IElementType = RtlumeTokenType("KEYWORD_JOIN") // join/join_any/join_none
    @JvmField val KEYWORD_SPECIFY: IElementType = RtlumeTokenType("KEYWORD_SPECIFY")
    @JvmField val KEYWORD_ENDSPECIFY: IElementType = RtlumeTokenType("KEYWORD_ENDSPECIFY")
    @JvmField val KEYWORD_PRIMITIVE: IElementType = RtlumeTokenType("KEYWORD_PRIMITIVE")
    @JvmField val KEYWORD_ENDPRIMITIVE: IElementType = RtlumeTokenType("KEYWORD_ENDPRIMITIVE")
    @JvmField val KEYWORD_TABLE: IElementType = RtlumeTokenType("KEYWORD_TABLE")
    @JvmField val KEYWORD_ENDTABLE: IElementType = RtlumeTokenType("KEYWORD_ENDTABLE")
    @JvmField val KEYWORD_COVERGROUP: IElementType = RtlumeTokenType("KEYWORD_COVERGROUP")
    @JvmField val KEYWORD_ENDGROUP: IElementType = RtlumeTokenType("KEYWORD_ENDGROUP")
    @JvmField val KEYWORD_PROPERTY: IElementType = RtlumeTokenType("KEYWORD_PROPERTY")
    @JvmField val KEYWORD_ENDPROPERTY: IElementType = RtlumeTokenType("KEYWORD_ENDPROPERTY")
    @JvmField val KEYWORD_SEQUENCE: IElementType = RtlumeTokenType("KEYWORD_SEQUENCE")
    @JvmField val KEYWORD_ENDSEQUENCE: IElementType = RtlumeTokenType("KEYWORD_ENDSEQUENCE")
    @JvmField val KEYWORD_CHECKER: IElementType = RtlumeTokenType("KEYWORD_CHECKER")
    @JvmField val KEYWORD_ENDCHECKER: IElementType = RtlumeTokenType("KEYWORD_ENDCHECKER")
    @JvmField val KEYWORD_CLOCKING: IElementType = RtlumeTokenType("KEYWORD_CLOCKING")
    @JvmField val KEYWORD_ENDCLOCKING: IElementType = RtlumeTokenType("KEYWORD_ENDCLOCKING")
    @JvmField val KEYWORD_CONFIG: IElementType = RtlumeTokenType("KEYWORD_CONFIG")
    @JvmField val KEYWORD_ENDCONFIG: IElementType = RtlumeTokenType("KEYWORD_ENDCONFIG")

    /** Every keyword token type (generic bucket + all structural ones), for ParserDefinition.getCommentTokens-style use. */
    @JvmField
    val KEYWORDS: TokenSet = TokenSet.create(
        KEYWORD,
        KEYWORD_BEGIN, KEYWORD_END,
        KEYWORD_MODULE, KEYWORD_MACROMODULE, KEYWORD_ENDMODULE,
        KEYWORD_FUNCTION, KEYWORD_ENDFUNCTION,
        KEYWORD_TASK, KEYWORD_ENDTASK,
        KEYWORD_CLASS, KEYWORD_ENDCLASS,
        KEYWORD_PACKAGE, KEYWORD_ENDPACKAGE,
        KEYWORD_INTERFACE, KEYWORD_ENDINTERFACE,
        KEYWORD_PROGRAM, KEYWORD_ENDPROGRAM,
        KEYWORD_GENERATE, KEYWORD_ENDGENERATE,
        KEYWORD_CASE, KEYWORD_ENDCASE,
        KEYWORD_FORK, KEYWORD_JOIN,
        KEYWORD_SPECIFY, KEYWORD_ENDSPECIFY,
        KEYWORD_PRIMITIVE, KEYWORD_ENDPRIMITIVE,
        KEYWORD_TABLE, KEYWORD_ENDTABLE,
        KEYWORD_COVERGROUP, KEYWORD_ENDGROUP,
        KEYWORD_PROPERTY, KEYWORD_ENDPROPERTY,
        KEYWORD_SEQUENCE, KEYWORD_ENDSEQUENCE,
        KEYWORD_CHECKER, KEYWORD_ENDCHECKER,
        KEYWORD_CLOCKING, KEYWORD_ENDCLOCKING,
        KEYWORD_CONFIG, KEYWORD_ENDCONFIG,
    )

    @JvmField
    val COMMENTS: TokenSet = TokenSet.create(LINE_COMMENT, BLOCK_COMMENT)

    @JvmField
    val STRINGS: TokenSet = TokenSet.create(STRING)

    @JvmField
    val WHITESPACE: TokenSet = TokenSet.create(WHITE_SPACE)

    /** "begin"-side of each structural pair -> matching "end"-side token type(s). */
    @JvmField
    val PAIR_OPEN_TO_CLOSE: Map<IElementType, IElementType> = mapOf(
        KEYWORD_BEGIN to KEYWORD_END,
        KEYWORD_MODULE to KEYWORD_ENDMODULE,
        KEYWORD_MACROMODULE to KEYWORD_ENDMODULE,
        KEYWORD_FUNCTION to KEYWORD_ENDFUNCTION,
        KEYWORD_TASK to KEYWORD_ENDTASK,
        KEYWORD_CLASS to KEYWORD_ENDCLASS,
        KEYWORD_PACKAGE to KEYWORD_ENDPACKAGE,
        KEYWORD_INTERFACE to KEYWORD_ENDINTERFACE,
        KEYWORD_PROGRAM to KEYWORD_ENDPROGRAM,
        KEYWORD_GENERATE to KEYWORD_ENDGENERATE,
        KEYWORD_CASE to KEYWORD_ENDCASE,
        KEYWORD_FORK to KEYWORD_JOIN,
        KEYWORD_SPECIFY to KEYWORD_ENDSPECIFY,
        KEYWORD_PRIMITIVE to KEYWORD_ENDPRIMITIVE,
        KEYWORD_TABLE to KEYWORD_ENDTABLE,
        KEYWORD_COVERGROUP to KEYWORD_ENDGROUP,
        KEYWORD_PROPERTY to KEYWORD_ENDPROPERTY,
        KEYWORD_SEQUENCE to KEYWORD_ENDSEQUENCE,
        KEYWORD_CHECKER to KEYWORD_ENDCHECKER,
        KEYWORD_CLOCKING to KEYWORD_ENDCLOCKING,
        KEYWORD_CONFIG to KEYWORD_ENDCONFIG,
    )
}
