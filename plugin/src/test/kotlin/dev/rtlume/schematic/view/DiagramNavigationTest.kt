package dev.rtlume.schematic.view

import dev.rtlume.schematic.DotNodeInfo
import dev.rtlume.schematic.DotNodeKind
import junit.framework.TestCase
import java.nio.file.Path
import java.nio.file.Paths

/** PLAN.md M23-D1: click target and tooltip of a diagram node. */
class DiagramNavigationTest : TestCase() {

    private val work: Path = Paths.get("/work/proj")

    private fun info(src: String?, type: String? = null, name: String = "u1") =
        DotNodeInfo("n1", name, src, DotNodeKind.CELL, type)

    fun testRelativePathResolvedAgainstWorkDirectory() {
        val t = diagramTarget(info("rtl/top.sv:20.14-20.19"), work)!!
        assertEquals(Paths.get("/work/proj/rtl/top.sv"), t.path)
        assertEquals(19, t.line)
        assertEquals(13, t.column)
    }

    fun testAbsolutePathKept() {
        val t = diagramTarget(info("/abs/dir/a.sv:3.2-3.9"), work)!!
        assertEquals(Paths.get("/abs/dir/a.sv"), t.path)
        assertEquals(2, t.line)
        assertEquals(1, t.column)
    }

    fun testDotDotNormalised() {
        assertEquals(Paths.get("/work/rtl/a.sv"), diagramTarget(info("../rtl/a.sv:1.1-1.2"), work)!!.path)
        assertEquals(Paths.get("/x/a.sv"), diagramTarget(info("/abs/../x/a.sv:1.1-1.2"), work)!!.path)
        assertEquals(Paths.get("/work/proj/a.sv"), diagramTarget(info("./sub/../a.sv:1.1-1.2"), work)!!.path)
    }

    fun testFirstLineAndColumnBecomeZero() {
        val t = diagramTarget(info("a.sv:1.1-1.5"), work)!!
        assertEquals(0, t.line)
        assertEquals(0, t.column)
    }

    fun testMultiSegmentUsesFirstParsable() {
        val t = diagramTarget(info("a.sv:5.3-5.9|b.sv:7.1-7.4"), work)!!
        assertEquals(Paths.get("/work/proj/a.sv"), t.path)
        assertEquals(4, t.line)
        assertEquals(2, t.column)
        val skip = diagramTarget(info("junk|b.sv:7.1-7.4"), work)!!
        assertEquals(Paths.get("/work/proj/b.sv"), skip.path)
        assertEquals(6, skip.line)
    }

    fun testNoTargetWhenSrcMissingOrUnparsable() {
        assertNull(diagramTarget(info(null), work))
        assertNull(diagramTarget(info(""), work))
        assertNull(diagramTarget(info("nonsense"), work))
        assertNull(diagramTarget(info("top.sv:0.0-0.0"), work))
    }

    fun testInvalidPathIsNull() {
        assertNull(diagramTarget(info("bad\u0000name.sv:1.1-1.2"), work))
    }

    fun testTooltipWithTypeUsesPrettyType() {
        assertEquals("u1 : leaf", diagramTooltip(info(null, "leaf")))
        assertEquals("u_and : \$and", diagramTooltip(info(null, "\$and", "u_and")))
        assertEquals("u2 : leaf", diagramTooltip(info(null, "\\leaf", "u2")))
    }

    fun testTooltipWithoutTypeIsName() {
        assertEquals("clk", diagramTooltip(info(null, null, "clk")))
    }

    fun testOffsetAsciiLineAndColumn() {
        val text = "abc\ndefgh\nij"
        assertEquals(4 + 2, diagramOffset(text, 1, 2))
        assertEquals(0, diagramOffset(text, 0, 0))
        assertEquals(10, diagramOffset(text, 2, 0))
    }

    fun testOffsetCountsBytesNotCharsAfterChinese() {
        // "中文" is 3 bytes per character: byte 6 is the 'x' at char index 2.
        val text = "中文x = 1;\n"
        assertEquals(2, diagramOffset(text, 0, 6))
        // a byte offset inside a character lands before that character
        assertEquals(1, diagramOffset(text, 0, 4))
    }

    fun testOffsetSurrogatePairIsFourBytes() {
        val text = "😀x" // U+1F600, 4 bytes in UTF-8, 2 chars
        assertEquals(2, diagramOffset(text, 0, 4))
    }

    fun testOffsetTabIsOneByte() {
        val text = "a\n\t\tfoo\n"
        assertEquals(2 + 2, diagramOffset(text, 1, 2))
    }

    fun testOffsetColumnPastLineEndIsCutToLineEnd() {
        val text = "ab\ncd\n"
        assertEquals(2, diagramOffset(text, 0, 99))
        assertEquals(5, diagramOffset(text, 1, 99))
    }

    fun testOffsetLinePastEndOfFileIsEndOfText() {
        val text = "ab\ncd"
        assertEquals(text.length, diagramOffset(text, 7, 3))
        assertEquals(text.length, diagramOffset(text, -1, 0))
        assertEquals(0, diagramOffset("", 0, 5))
        assertEquals(0, diagramOffset("", 3, 5))
    }

    fun testOffsetCrLfLineEndsAreNotColumns() {
        val text = "ab\r\ncd\r\n"
        assertEquals(2, diagramOffset(text, 0, 5))
        assertEquals(4 + 1, diagramOffset(text, 1, 1))
    }

    fun testOffsetUtf8LengthBoundaries() {
        // (code point, UTF-8 byte length): each side of the 1/2, 2/3 and 3/4 byte boundaries
        val cases = listOf(0x7F to 1, 0x80 to 2, 0x7FF to 2, 0x800 to 3, 0xFFFF to 3, 0x10000 to 4)
        for ((cp, len) in cases) {
            val s = String(Character.toChars(cp))
            val text = s + "x"
            val hex = Integer.toHexString(cp)
            // a column of exactly the character's byte length lands right after it, one byte less lands before it
            assertEquals("U+$hex whole", s.length, diagramOffset(text, 0, len))
            assertEquals("U+$hex inside", 0, diagramOffset(text, 0, len - 1))
            assertEquals("U+$hex plus x", s.length + 1, diagramOffset(text, 0, len + 1))
        }
    }

    fun testOffsetNonUtf8CharsetCountsItsOwnBytes() {
        // In ISO-8859-1 'é' is one byte, in UTF-8 two.
        val text = "éx"
        assertEquals(1, diagramOffset(text, 0, 1, Charsets.ISO_8859_1))
        assertEquals(0, diagramOffset(text, 0, 1, Charsets.UTF_8))
    }
}
