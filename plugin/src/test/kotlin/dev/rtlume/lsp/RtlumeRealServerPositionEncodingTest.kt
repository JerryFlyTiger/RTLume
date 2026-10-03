package dev.rtlume.lsp

import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.util.getLsp4jPosition
import com.intellij.testFramework.PlatformTestUtil
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier

/**
 * PLAN.md M10-1b: against real slang-server v0.3.0, whose `Position.character` is a UTF-8 *byte*
 * column. Without the stdio transcoder ([dev.rtlume.lsp.encoding.LspTranscodingProcess], wired in
 * [RtlumeLspClientDescriptor.startServerProcess]) diagnostics on lines with CJK/emoji land on the
 * wrong characters, definition requests resolve to the wrong identifier, and (if the IDE sent incremental
 * edits) the server's copy of such a line gets corrupted. The transcoder therefore downgrades the server
 * to Full sync so the IDE sends whole-document `didChange`s; the didChange test below pins that the
 * edit still reaches the server intact.
 *
 * Requires slang-server on PATH; fails (does not skip) if it's missing, same rule as the other
 * real-server tests. Waits poll with generous limits (CI is 3-4x slower than a local run).
 */
class RtlumeRealServerPositionEncodingTest : RtlumeHeavyLspTestCase() {

    private val undeclared = Regex("""use of undeclared identifier '(.+)'""")

    /** (identifier named by the message, text actually covered by the highlight) for every undeclared-identifier error. */
    private fun undeclaredHighlights(): List<Pair<String, String>> {
        val text = myFixture.editor.document.text
        return myFixture.doHighlighting().mapNotNull { info: HighlightInfo ->
            val m = undeclared.matchEntire(info.description ?: return@mapNotNull null) ?: return@mapNotNull null
            m.groupValues[1] to text.substring(info.startOffset, info.endOffset)
        }
    }

    private fun openSource(): String {
        val text = """
            module m;
              /* 註解😀 */ wire w_a = undef_x;
              initial ${'$'}display("溫度 %d", undef_cjk_str);
              /* 😀😀 */ wire w_b = undef_emoji_cmt;
              /* 註解 */ wire w_cjk = undef_old;
            endmodule
        """.trimIndent() + "\n"
        val psiFile = myFixture.addFileToProject("posenc.sv", text)
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)
        return text
    }

    private fun waitForUndeclared(names: Set<String>) {
        PlatformTestUtil.waitWithEventsDispatching(
            "expected undeclared-identifier diagnostics $names, have ${undeclaredHighlights().map { it.first }}",
            { undeclaredHighlights().map { it.first }.toSet().containsAll(names) },
            60,
        )
    }

    fun testDiagnosticRangesCoverExactlyTheIdentifierAfterNonAscii() {
        openSource()
        waitForUndeclared(setOf("undef_x", "undef_cjk_str", "undef_emoji_cmt", "undef_old"))
        val highlights = undeclaredHighlights()
        for ((name, covered) in highlights) {
            assertEquals("highlight for '$name' covers the wrong text", name, covered)
        }
    }

    fun testEditOnNonAsciiLineReachesServerIntactAsFullDocumentChange() {
        openSource()
        waitForUndeclared(setOf("undef_old"))

        val document = myFixture.editor.document
        val start = document.text.indexOf("undef_old")
        assertTrue(start > 0)
        WriteCommandAction.runWriteCommandAction(project) {
            document.replaceString(start, start + "undef_old".length, "undef_new_name")
        }

        waitForUndeclared(setOf("undef_new_name"))
        val highlights = undeclaredHighlights()
        for ((name, covered) in highlights) {
            assertEquals("highlight for '$name' covers the wrong text", name, covered)
        }
        val names = highlights.map { it.first }
        assertTrue("old name must be gone after the edit, got $names", "undef_old" !in names)
        // A mangled server copy (e.g. a UTF-16 edit range applied as a byte range) would yield an identifier such as
        // `w_cjundef_new_name_old`, i.e. an undeclared-identifier name that is none of the expected ones.
        val expected = setOf("undef_x", "undef_cjk_str", "undef_emoji_cmt", "undef_new_name")
        assertEquals("unexpected diagnostics (server text corrupted?): $names", expected, names.toSet())
    }

    /** Definition locations as (uri, start position), whichever of Location / LocationLink the server answers with. */
    private fun definitionAt(fileUri: String, position: Position): List<Pair<String, Position>> {
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        val result = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.definition(DefinitionParams(TextDocumentIdentifier(fileUri), position))
        } ?: return emptyList()
        return if (result.isLeft) result.left.map { it.uri to it.range.start }
        else result.right.map { it.targetUri to it.targetSelectionRange.start }
    }

    /** Polls until the server answers a non-empty definition (it needs time to index the workspace). */
    private fun awaitDefinition(fileUri: String, position: Position): List<Pair<String, Position>> {
        val deadline = System.currentTimeMillis() + 60_000
        while (true) {
            val r = definitionAt(fileUri, position)
            if (r.isNotEmpty() || System.currentTimeMillis() > deadline) return r
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(500)
        }
    }

    /** UTF-16 (line, column) of [offset] in [text]. */
    private fun lineCol(text: String, offset: Int): Pair<Int, Int> {
        val line = text.substring(0, offset).count { it == '\n' }
        return line to offset - (text.lastIndexOf('\n', offset - 1) + 1)
    }

    fun testDefinitionSkipsDecoyAndLandsExactlyOnNameAfterNonAscii() {
        val text = """
            module m;
              logic decoy_sig;
              /* 宣告 */ logic real_sig;
              logic y;
              /* 註解註解 */ assign y = decoy_sig ^ real_sig;
            endmodule
        """.trimIndent() + "\n"
        val psiFile = myFixture.addFileToProject("defdecoy.sv", text)
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        // Column arithmetic for the use line `  /* 註解註解 */ assign y = decoy_sig ^ real_sig;`:
        //   4 CJK chars before the identifiers = 4 UTF-16 units but 12 bytes, i.e. +8 bytes.
        //   `decoy_sig` occupies UTF-16 cols 24..32, `real_sig` starts at UTF-16 col 36 (byte col 44).
        //   The IDE sends the UTF-16 col 36. Read as a BYTE col, 36 is the char 8 positions earlier,
        //   UTF-16 col 28 = index 4 ('y') inside `decoy_sig`: an untranscoded server resolves the decoy.
        val useLine = text.lines()[4]
        val u16 = useLine.indexOf("real_sig")
        val decoyStart = useLine.indexOf("decoy_sig")
        assertEquals(36, u16)
        assertEquals(44, useLine.substring(0, u16).toByteArray(Charsets.UTF_8).size)
        assertEquals(24, decoyStart)
        // UTF-16 col whose byte offset equals u16: where an untranscoded server would think the cursor is.
        val misread = (0..useLine.length).first { useLine.substring(0, it).toByteArray(Charsets.UTF_8).size >= u16 }
        assertEquals(28, misread)
        assertTrue("misread col $misread must fall inside decoy_sig", misread in decoyStart until decoyStart + "decoy_sig".length)
        // The target line `  /* 宣告 */ logic real_sig;` has 2 CJK chars before the name (+4 bytes): name at UTF-16 col 17, byte col 21.
        // A server answer in bytes that is not converted back would put the cursor at 21.
        val declOffset = text.indexOf("real_sig")
        val (declLine, declCol) = lineCol(text, declOffset)
        assertEquals(2, declLine)
        assertEquals(17, declCol)

        val uri = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)
            .first().descriptor.getFileUri(psiFile.virtualFile)
        val useOffset = text.indexOf(useLine) + u16
        val result = awaitDefinition(uri, getLsp4jPosition(myFixture.editor.document, useOffset))
        assertEquals("expected exactly one definition location, got $result", 1, result.size)
        assertEquals(uri, result[0].first)
        assertEquals(
            "definition must land exactly on the start of real_sig's declaration (line 2, col 17); " +
                "line 1 would mean the decoy was resolved",
            Position(declLine, declCol), result[0].second,
        )
    }

    fun testDefinitionIntoUnopenedFileLandsExactlyOnNameAfterNonAscii() {
        val otherText = "/* 註解 */ module other_target;\nendmodule\n"
        val otherFile = myFixture.addFileToProject("defother.sv", otherText)
        val mainFile = myFixture.addFileToProject(
            "defmain.sv",
            "module main_m;\n  other_target u();\nendmodule\n",
        )
        myFixture.configureFromExistingVirtualFile(mainFile.virtualFile)
        openFileAndWaitForLspClient(mainFile.virtualFile)
        // The request is sent straight to the client (no navigation), so the platform never opens defother.sv:
        // the transcoder's store has no text for it and must read it from disk.
        assertFalse("defother.sv must not be open in an editor", FileEditorManager.getInstance(project).isFileOpen(otherFile.virtualFile))

        // `/* 註解 */ module other_target;`: 2 CJK chars (+4 bytes), name at UTF-16 col 16 / byte col 20.
        val (declLine, declCol) = lineCol(otherText, otherText.indexOf("other_target"))
        assertEquals(0, declLine)
        assertEquals(16, declCol)

        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        val mainUri = client.descriptor.getFileUri(mainFile.virtualFile)
        val otherUri = client.descriptor.getFileUri(otherFile.virtualFile)
        val usePos = Position(1, "  ".length + 1)
        val result = awaitDefinition(mainUri, usePos)
        assertFalse("defother.sv must still not be open after the request", FileEditorManager.getInstance(project).isFileOpen(otherFile.virtualFile))
        assertEquals("expected exactly one definition location, got $result", 1, result.size)
        assertEquals(otherUri, result[0].first)
        assertEquals(
            "definition into the unopened file must land exactly on the start of other_target (line 0, col 16)",
            Position(declLine, declCol), result[0].second,
        )
    }

    /**
     * slang-server sends URIs in decoded form (raw CJK) while the IDE sends them percent-encoded; the
     * transcoder's text store must map both to one file, or conversion is silently skipped under a
     * non-ASCII directory.
     */
    fun testRangesAndCrossFileDefinitionExactUnderCjkDirectory() {
        val otherText = "/* 註解 */ module cjk_target;\nendmodule\n"
        val otherFile = myFixture.addFileToProject("目錄/cjk_other.sv", otherText)
        val text = """
            module cjk_main;
              /* 註解😀 */ wire w_a = undef_in_cjk_dir;
              cjk_target u();
            endmodule
        """.trimIndent() + "\n"
        val psiFile = myFixture.addFileToProject("目錄/posenc_cjk.sv", text)
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)
        assertFalse("cjk_other.sv must not be open in an editor", FileEditorManager.getInstance(project).isFileOpen(otherFile.virtualFile))

        waitForUndeclared(setOf("undef_in_cjk_dir"))
        for ((name, covered) in undeclaredHighlights()) {
            assertEquals("highlight for '$name' covers the wrong text", name, covered)
        }

        val (declLine, declCol) = lineCol(otherText, otherText.indexOf("cjk_target"))
        assertEquals(0, declLine)
        assertEquals(16, declCol)
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        val mainUri = client.descriptor.getFileUri(psiFile.virtualFile)
        val result = awaitDefinition(mainUri, Position(2, "  ".length + 1))
        assertEquals("expected exactly one definition location, got $result", 1, result.size)
        assertEquals(
            "definition into the unopened file under a CJK directory must land exactly on cjk_target (line 0, col 16)",
            Position(declLine, declCol), result[0].second,
        )
    }

    private fun hoverText(h: Hover): String {
        val c = h.contents
        return if (c.isRight) c.right.value
        else c.left.joinToString("\n") { if (it.isLeft) it.left else it.right.value }
    }

    /** Polls until the server answers a non-null hover (it needs time to index the workspace). */
    private fun awaitHover(fileUri: String, position: Position): Hover? {
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        val deadline = System.currentTimeMillis() + 60_000
        while (true) {
            val r = client.sendRequestSync(15_000) { server ->
                server.textDocumentService.hover(HoverParams(TextDocumentIdentifier(fileUri), position))
            }
            if (r != null || System.currentTimeMillis() > deadline) return r
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(500)
        }
    }

    fun testHoverSkipsDecoyAndRangeCoversExactlyTheNameAfterNonAscii() {
        val text = """
            module m;
              logic [3:0] decoy_sig;
              /* 宣告 */ logic [7:0] real_sig;
              logic y;
              /* 註解註解 */ assign y = decoy_sig ^ real_sig;
            endmodule
        """.trimIndent() + "\n"
        val psiFile = myFixture.addFileToProject("hoverdecoy.sv", text)
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        // Same arithmetic as the definition decoy test, on the use line
        // `  /* 註解註解 */ assign y = decoy_sig ^ real_sig;`:
        //   4 CJK chars = 4 UTF-16 units but 12 bytes (+8). `decoy_sig` = UTF-16 cols 24..32,
        //   `real_sig` starts at UTF-16 col 36 (byte col 44) and ends (exclusive) at UTF-16 col 44 (byte col 52).
        //   The IDE sends UTF-16 col 36 + 1 (inside the name). Read as a BYTE col that is the char 8 positions
        //   earlier, i.e. inside `decoy_sig`: an untranscoded server hovers the decoy (`logic [3:0]`).
        val useLine = text.lines()[4]
        val u16 = useLine.indexOf("real_sig")
        val decoyStart = useLine.indexOf("decoy_sig")
        assertEquals(36, u16)
        assertEquals(24, decoyStart)
        assertEquals(44, useLine.substring(0, u16).toByteArray(Charsets.UTF_8).size)
        val hoverCol = u16 + 1
        val misread = (0..useLine.length).first { useLine.substring(0, it).toByteArray(Charsets.UTF_8).size >= hoverCol }
        assertEquals(29, misread)
        assertTrue("misread col $misread must fall inside decoy_sig", misread in decoyStart until decoyStart + "decoy_sig".length)

        val uri = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)
            .first().descriptor.getFileUri(psiFile.virtualFile)
        val hover = awaitHover(uri, Position(4, hoverCol))
        assertNotNull("expected slang-server to answer textDocument/hover", hover)
        val content = hoverText(hover!!)
        assertTrue("hover must describe real_sig, got: $content", content.contains("real_sig"))
        assertTrue("hover must show real_sig's [7:0] type, got: $content", content.contains("[7:0]"))
        assertFalse("hover must not describe the decoy, got: $content", content.contains("decoy_sig") || content.contains("[3:0]"))
        // slang-server v0.3.0 answers hover with `range = null` (probed), so the return-direction conversion cannot be
        // verified through hover; only the request-direction one is (decoy). If a future server adds a range,
        // add an assertion that it covers exactly `real_sig` (UTF-16 cols 36..44).
    }

    private fun inlayHints(fileUri: String, range: Range): List<InlayHint> {
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        return client.sendRequestSync(15_000) { server ->
            server.textDocumentService.inlayHint(InlayHintParams(TextDocumentIdentifier(fileUri), range))
        } ?: emptyList()
    }

    fun testInlayHintPositionsAndRequestRangeAfterNonAscii() {
        val text = """
            module adder(input logic a, input logic b);
            endmodule

            module top;
              logic w_a, w_b;
              /* 註解註解 */ adder u(w_a, w_b);
            endmodule
        """.trimIndent() + "\n"
        val psiFile = myFixture.addFileToProject("inlaypos.sv", text)
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        // Line 5 `  /* 註解註解 */ adder u(w_a, w_b);`: 4 CJK chars = 4 UTF-16 units but 12 bytes (+8).
        //   Hints sit at the start of each argument: `w_a` UTF-16 col 21 (byte 29), `w_b` UTF-16 col 26 (byte 34);
        //   the line is 31 UTF-16 units long (39 bytes).
        //   Return direction: a server answer in bytes not converted back would put the hints at 29 / 34.
        //   Request-range columns are NOT covered: probed, slang-server v0.3.0 filters hints by line only. An
        //   untranscoded run still returned `w_b`'s hint for range end (5,31) (byte-misread to UTF-16 col 23, before
        //   `w_b` at col 26) and for start (5,26) it returned `w_a`'s hint too. So a range-column misread cannot be
        //   observed through this server; the wide whole-line range below is what is sent.
        val lineNo = 5
        val line = text.lines()[lineNo]
        val aCol = line.indexOf("w_a")
        val bCol = line.indexOf("w_b")
        assertEquals(21, aCol)
        assertEquals(26, bCol)
        assertEquals(29, line.substring(0, aCol).toByteArray(Charsets.UTF_8).size)
        assertEquals(34, line.substring(0, bCol).toByteArray(Charsets.UTF_8).size)
        assertEquals(31, line.length)
        assertEquals(39, line.toByteArray(Charsets.UTF_8).size)

        val uri = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)
            .first().descriptor.getFileUri(psiFile.virtualFile)
        fun hintsAt(range: Range): List<Pair<Position, String>> =
            inlayHints(uri, range).filter { it.position.line == lineNo }
                .map { it.position to (if (it.label.isLeft) it.label.left else it.label.right.joinToString("") { p -> p.value }) }
                .sortedBy { it.first.character }

        // Wide range: also waits until the server has produced hints (needs time to elaborate).
        val wide = Range(Position(0, 0), Position(lineNo + 1, 0))
        val deadline = System.currentTimeMillis() + 60_000
        while (hintsAt(wide).size < 2 && System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(500)
        }
        val all = hintsAt(wide)
        assertEquals("hint positions must be exact UTF-16 argument starts, got $all",
            listOf(Position(lineNo, aCol), Position(lineNo, bCol)), all.map { it.first })
        assertEquals(listOf("a:", "b:"), all.map { it.second })
    }
}
