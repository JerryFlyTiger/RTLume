package dev.rtlume.lang

import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.options.colors.AttributesDescriptor
import com.intellij.openapi.options.colors.ColorSettingsPage
import javax.swing.Icon

/**
 * Demo text exercises every highlighter category (M1 requirement); keep in
 * sync with [RtlumeHighlightingColors] if new categories are added.
 */
private val DEMO_TEXT = """
`define WIDTH 8
`begin_keywords "1800-2017"
(* full_case, parallel_case *)
module top #(parameter int W = `WIDTH) (
    input logic clk,
    input logic [W-1:0] data,
    output logic [W-1:0] q
);
    // line comment
    /* block
       comment */
    logic [W-1:0] \escaped+name ;
    int unsized = 'x;
    logic [7:0] sized = 8'hFF;
    real r = 1.5e2;
    time t = 10ns;
    string s = "hello\nworld";

    always_ff @(posedge clk) begin
        if (data == q)
            q <= data + 1'b1;
        else
            q <= data;
    end

    initial begin
        ${'$'}display("top", top);
    end
endmodule
`end_keywords
"""

private val DESCRIPTORS = arrayOf(
    AttributesDescriptor("Keyword", RtlumeHighlightingColors.KEYWORD),
    AttributesDescriptor("Identifier", RtlumeHighlightingColors.IDENTIFIER),
    AttributesDescriptor("Escaped identifier", RtlumeHighlightingColors.ESCAPED_IDENTIFIER),
    AttributesDescriptor("System identifier", RtlumeHighlightingColors.SYSTEM_IDENTIFIER),
    AttributesDescriptor("Compiler directive", RtlumeHighlightingColors.DIRECTIVE),
    AttributesDescriptor("Macro usage", RtlumeHighlightingColors.MACRO_USAGE),
    AttributesDescriptor("Number", RtlumeHighlightingColors.NUMBER),
    AttributesDescriptor("String", RtlumeHighlightingColors.STRING),
    AttributesDescriptor("Line comment", RtlumeHighlightingColors.LINE_COMMENT),
    AttributesDescriptor("Block comment", RtlumeHighlightingColors.BLOCK_COMMENT),
    AttributesDescriptor("Operator", RtlumeHighlightingColors.OPERATOR),
    AttributesDescriptor("Parentheses", RtlumeHighlightingColors.PARENTHESES),
    AttributesDescriptor("Brackets", RtlumeHighlightingColors.BRACKETS),
    AttributesDescriptor("Braces", RtlumeHighlightingColors.BRACES),
    AttributesDescriptor("Attribute", RtlumeHighlightingColors.ATTRIBUTE),
    AttributesDescriptor("Bad character", RtlumeHighlightingColors.BAD_CHARACTER),
)

class SystemVerilogColorSettingsPage : ColorSettingsPage {
    override fun getIcon(): Icon = RtlumeIcons.FILE
    override fun getHighlighter(): SyntaxHighlighter = RtlumeSyntaxHighlighter(RtlumeKeywords.SYSTEM_VERILOG_DEFAULT)
    override fun getDemoText(): String = DEMO_TEXT
    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey>? = null
    override fun getAttributeDescriptors(): Array<AttributesDescriptor> = DESCRIPTORS
    override fun getColorDescriptors(): Array<com.intellij.openapi.options.colors.ColorDescriptor> =
        com.intellij.openapi.options.colors.ColorDescriptor.EMPTY_ARRAY
    override fun getDisplayName(): String = "SystemVerilog"
}

class VerilogColorSettingsPage : ColorSettingsPage {
    override fun getIcon(): Icon = RtlumeIcons.FILE
    override fun getHighlighter(): SyntaxHighlighter = RtlumeSyntaxHighlighter(RtlumeKeywords.VERILOG_DEFAULT)
    override fun getDemoText(): String = DEMO_TEXT
    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey>? = null
    override fun getAttributeDescriptors(): Array<AttributesDescriptor> = DESCRIPTORS
    override fun getColorDescriptors(): Array<com.intellij.openapi.options.colors.ColorDescriptor> =
        com.intellij.openapi.options.colors.ColorDescriptor.EMPTY_ARRAY
    override fun getDisplayName(): String = "Verilog"
}
