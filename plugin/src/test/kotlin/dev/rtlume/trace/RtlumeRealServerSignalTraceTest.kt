package dev.rtlume.trace

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.RtlumeHeavyLspTestCase
import java.util.concurrent.TimeUnit

/**
 * PLAN.md M15a: [RtlumeSignalTrace] against real slang-server with a design loaded (`.slang/server.json` build file).
 * `w` and its driver `d` are declared on lines with CJK text before them, so a UTF-8 byte vs UTF-16 column mix-up
 * shows in both directions: the caret column sent to `slang.getInstances` and the location column that comes back.
 * `sub` is instantiated twice, so `sub.r` has two hierarchical paths whose cone results are the same location.
 */
class RtlumeRealServerSignalTraceTest : RtlumeHeavyLspTestCase() {

    private val subText = "/* 中文 */ module sub(input logic a);\n" +
        "  logic r;\n" +
        "  assign r = a;\n" +
        "endmodule\n"
    private val topText = "module top;\n" +
        "  /* 中文 */ logic w;\n" +
        "  /* 中文 */ logic d;\n" +
        "  assign w = d;\n" +
        "  sub u_sub1(.a(w));\n" +
        "  sub u_sub2(.a(w));\n" +
        "endmodule\n"

    private fun setUpDesign(): Pair<VirtualFile, VirtualFile> {
        myFixture.addFileToProject(".slang/server.json", "{\"build\":\"d.f\"}\n")
        myFixture.addFileToProject("d.f", "top.sv\nsub.sv\n")
        val top = myFixture.addFileToProject("top.sv", topText).virtualFile
        val sub = myFixture.addFileToProject("sub.sv", subText).virtualFile
        myFixture.configureFromExistingVirtualFile(top)
        openFileAndWaitForLspClient(top)
        return top to sub
    }

    private fun trace(file: VirtualFile, offset: Int, direction: RtlumeSignalTraceDirection): RtlumeSignalTraceResult {
        val document = FileDocumentManager.getInstance().getDocument(file)!!
        return ApplicationManager.getApplication().executeOnPooledThread<RtlumeSignalTraceResult> {
            RtlumeSignalTrace.trace(project, file, document, offset, direction)
        }.get(40, TimeUnit.SECONDS)
    }

    private fun waitForDesign(top: VirtualFile, wOffset: Int) {
        var last: RtlumeSignalTraceResult? = null
        PlatformTestUtil.waitWithEventsDispatching(
            { "design never loaded: slang.getInstances stayed empty at top.w; last=$last" },
            { last = trace(top, wOffset, RtlumeSignalTraceDirection.DRIVERS); last is RtlumeSignalTraceResult.Found },
            40,
        )
    }

    fun testDriversAcrossCjkLinesTranscodesBothDirections() {
        val (top, _) = setUpDesign()
        val wOffset = topText.indexOf("logic w;") + "logic ".length
        waitForDesign(top, wOffset)

        // Request direction: a UTF-16 column sent untranscoded makes getInstances return [] (NoSignal).
        val result = trace(top, wOffset, RtlumeSignalTraceDirection.DRIVERS)
        assertTrue("expected Found for top.w, got $result", result is RtlumeSignalTraceResult.Found)
        result as RtlumeSignalTraceResult.Found
        assertEquals(listOf("top.w"), result.paths)
        assertTrue("expected at least one driver location, got $result", result.locations.isNotEmpty())

        // Response direction: the driver is `d`; its column must be the UTF-16 one, not the byte one.
        val line = 2
        val lineText = topText.lines()[line]
        val utf16Col = lineText.indexOf("d;")
        val byteCol = lineText.substring(0, utf16Col).toByteArray(Charsets.UTF_8).size
        assertTrue("test setup: byte and UTF-16 columns must differ", utf16Col != byteCol)
        val dLoc = result.locations.singleOrNull { it.range.start.line == line }
        assertNotNull("no driver location on line $line: ${result.locations}", dLoc)
        assertTrue(dLoc!!.uri.endsWith("/top.sv"))
        assertEquals(utf16Col, dLoc.range.start.character)
        assertEquals(utf16Col + 1, dLoc.range.end.character)
        assertTrue(dLoc.range.start.character != byteCol)
    }

    fun testCaretJustPastIdentifierStillResolves() {
        val (top, _) = setUpDesign()
        val wOffset = topText.indexOf("logic w;") + "logic ".length
        waitForDesign(top, wOffset)
        val result = trace(top, wOffset + 1, RtlumeSignalTraceDirection.DRIVERS)
        assertTrue("caret at identifier end should resolve, got $result", result is RtlumeSignalTraceResult.Found)
    }

    fun testLoadsOfDriverSignal() {
        val (top, _) = setUpDesign()
        val wOffset = topText.indexOf("logic w;") + "logic ".length
        waitForDesign(top, wOffset)
        val dOffset = topText.indexOf("logic d;") + "logic ".length
        val result = trace(top, dOffset, RtlumeSignalTraceDirection.LOADS) as RtlumeSignalTraceResult.Found
        // d feeds w: the load is w's declaration (line 1).
        assertEquals(listOf(1), result.locations.map { it.range.start.line })
    }

    fun testMultiInstanceConeIsDeduplicated() {
        val (top, sub) = setUpDesign()
        waitForDesign(top, topText.indexOf("logic w;") + "logic ".length)
        val rOffset = subText.indexOf("logic r;") + "logic ".length
        val result = trace(sub, rOffset, RtlumeSignalTraceDirection.DRIVERS)
        assertTrue("expected Found, got $result", result is RtlumeSignalTraceResult.Found)
        result as RtlumeSignalTraceResult.Found
        assertEquals(2, result.paths.size)
        assertEquals("expected one de-duplicated location, got ${result.locations}", 1, result.locations.size)
        val loc = result.locations.single()
        assertTrue(loc.uri.endsWith("/sub.sv"))
        val aCol = subText.lines()[0].indexOf("a)")
        assertEquals(0, loc.range.start.line)
        assertEquals(aCol, loc.range.start.character)
        assertEquals(aCol + 1, loc.range.end.character)
    }

    fun testModuleKeywordAndModuleNames() {
        val (top, sub) = setUpDesign()
        waitForDesign(top, topText.indexOf("logic w;") + "logic ".length)

        val keyword = trace(sub, subText.indexOf("module") + 1, RtlumeSignalTraceDirection.DRIVERS)
        assertSame("caret on the module keyword", RtlumeSignalTraceResult.NoSignal, keyword)

        // A module name in its own declaration is not an instance position: getInstances returns [] there.
        val subName = trace(sub, subText.indexOf("sub(") + 1, RtlumeSignalTraceDirection.DRIVERS)
        assertSame("caret on a non-top module name", RtlumeSignalTraceResult.NoSignal, subName)

        // The top module's name is an instance position: getInstances -> ["top"], the cone on it errors -> no locations.
        val topName = trace(top, topText.indexOf("top") + 1, RtlumeSignalTraceDirection.DRIVERS)
        assertTrue("expected Found for top module name, got $topName", topName is RtlumeSignalTraceResult.Found)
        topName as RtlumeSignalTraceResult.Found
        assertEquals(listOf("top"), topName.paths)
        assertTrue("cone of a module path must be empty, got ${topName.locations}", topName.locations.isEmpty())
    }
}
