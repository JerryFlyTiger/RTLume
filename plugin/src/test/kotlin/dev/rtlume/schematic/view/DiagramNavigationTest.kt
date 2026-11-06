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
}
