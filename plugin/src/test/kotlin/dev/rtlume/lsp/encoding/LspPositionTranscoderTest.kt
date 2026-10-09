package dev.rtlume.lsp.encoding

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.nio.file.Files
import junit.framework.TestCase

class LspPositionTranscoderTest : TestCase() {
    private val emo = "  /* 😀😀 */ wire w_emo = undef_emoji_cmt;" // name: u16 26, byte 30
    private val cjk = "  initial \$display(\"溫度 %d\", undef_cjk_str);" // name: u16 28, byte 32
    private val uriA = "file:///tmp/rtlume-a.sv"
    private val uriB = "file:///tmp/rtlume-b.sv"

    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8)
    private fun json(b: ByteArray): JsonObject = JsonParser.parseString(String(b, Charsets.UTF_8)).asJsonObject
    private fun esc(s: String) = com.google.gson.Gson().toJson(s)

    private fun initialized(initResult: String = """{"capabilities":{"textDocumentSync":2}}"""): LspPositionTranscoder {
        val t = LspPositionTranscoder()
        t.clientToServer(bytes("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}"""))
        t.serverToClient(bytes("""{"jsonrpc":"2.0","id":1,"result":$initResult}"""))
        return t
    }

    private fun open(t: LspPositionTranscoder, uri: String, text: String, version: Int = 1) {
        t.clientToServer(bytes("""{"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":{"uri":"$uri","languageId":"systemverilog","version":$version,"text":${esc(text)}}}}"""))
    }

    private fun range(l: Int, a: Int, b: Int) =
        """{"start":{"line":$l,"character":$a},"end":{"line":$l,"character":$b}}"""

    private fun chars(r: JsonObject): Pair<Int, Int> =
        r.getAsJsonObject("start").get("character").asInt to r.getAsJsonObject("end").get("character").asInt

    fun testPublishDiagnosticsWithRelatedInformationInOtherFile() {
        val t = initialized()
        open(t, uriA, "\n$emo\n")
        open(t, uriB, "$cjk\n")
        val msg = """{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uriA","diagnostics":[
            {"range":${range(1, 30, 45)},"message":"x","relatedInformation":[{"location":{"uri":"$uriB","range":${range(0, 32, 45)}},"message":"y"}]}]}}"""
        val out = json(t.serverToClient(bytes(msg)))
        val d = out.getAsJsonObject("params").getAsJsonArray("diagnostics")[0].asJsonObject
        assertEquals(26 to 41, chars(d.getAsJsonObject("range")))
        val rel = d.getAsJsonArray("relatedInformation")[0].asJsonObject.getAsJsonObject("location")
        assertEquals(28 to 41, chars(rel.getAsJsonObject("range")))
        assertEquals(1, d.getAsJsonObject("range").getAsJsonObject("start").get("line").asInt)
    }

    fun testDefinitionResponseLocationArray() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        open(t, uriB, "$cjk\n")
        t.clientToServer(bytes("""{"jsonrpc":"2.0","id":7,"method":"textDocument/definition","params":{"textDocument":{"uri":"$uriA"},"position":{"line":0,"character":26}}}"""))
        val resp = """{"jsonrpc":"2.0","id":7,"result":[{"uri":"$uriB","range":${range(0, 32, 45)}}]}"""
        val r = json(t.serverToClient(bytes(resp))).getAsJsonArray("result")[0].asJsonObject
        assertEquals(28 to 41, chars(r.getAsJsonObject("range")))
    }

    fun testDefinitionResponseLocationLinkOriginUsesRequestDocument() {
        val t = initialized()
        // request doc: five 2-byte chars (shift 5) so origin bytes 10..20 are 5..15 in UTF-16
        open(t, uriA, "${"µ".repeat(5)}${"a".repeat(60)}\n")
        open(t, uriB, "$cjk\n") // target doc: bytes 10..20 are ASCII, name at byte 32 is u16 28
        t.clientToServer(bytes("""{"jsonrpc":"2.0","id":"abc","method":"textDocument/definition","params":{"textDocument":{"uri":"$uriA"},"position":{"line":0,"character":26}}}"""))
        val resp = """{"jsonrpc":"2.0","id":"abc","result":[{"originSelectionRange":${range(0, 10, 20)},"targetUri":"$uriB","targetRange":${range(0, 32, 45)},"targetSelectionRange":${range(0, 32, 45)}}]}"""
        val r = json(t.serverToClient(bytes(resp))).getAsJsonArray("result")[0].asJsonObject
        assertEquals(5 to 15, chars(r.getAsJsonObject("originSelectionRange"))) // request document
        assertEquals(28 to 41, chars(r.getAsJsonObject("targetRange"))) // target document (request doc would give 27..40)
        assertEquals(28 to 41, chars(r.getAsJsonObject("targetSelectionRange")))
    }

    fun testHoverRequestClientToServer() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        val req = """{"jsonrpc":"2.0","id":2,"method":"textDocument/hover","params":{"textDocument":{"uri":"$uriA"},"position":{"line":0,"character":26}}}"""
        val out = json(t.clientToServer(bytes(req)))
        assertEquals(30, out.getAsJsonObject("params").getAsJsonObject("position").get("character").asInt)
    }

    fun testResponseWithoutUriUsesRequestDocumentAndIsForgottenAfterResponse() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        t.clientToServer(bytes("""{"jsonrpc":"2.0","id":3,"method":"textDocument/inlayHint","params":{"textDocument":{"uri":"$uriA"},"range":${range(0, 0, 50)}}}"""))
        val resp = """{"jsonrpc":"2.0","id":3,"result":[{"position":{"line":0,"character":30},"label":"x"}]}"""
        val out = json(t.serverToClient(bytes(resp)))
        assertEquals(26, out.getAsJsonArray("result")[0].asJsonObject.getAsJsonObject("position").get("character").asInt)
        // second response with the same id: mapping is gone, left untouched
        val again = bytes(resp)
        assertSame(again, t.serverToClient(again))
    }

    fun testWorkspaceEditChangesKeyAndDocumentChanges() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        open(t, uriB, "$cjk\n")
        val edit = """{"jsonrpc":"2.0","id":9,"method":"workspace/applyEdit","params":{"edit":{
            "changes":{"$uriA":[{"range":${range(0, 30, 45)},"newText":"n"}]},
            "documentChanges":[{"textDocument":{"uri":"$uriB","version":1},"edits":[{"range":${range(0, 32, 45)},"newText":"m"}]}]}}}"""
        val e = json(t.serverToClient(bytes(edit))).getAsJsonObject("params").getAsJsonObject("edit")
        val ch = e.getAsJsonObject("changes").getAsJsonArray(uriA)[0].asJsonObject
        assertEquals(26 to 41, chars(ch.getAsJsonObject("range")))
        val dc = e.getAsJsonArray("documentChanges")[0].asJsonObject.getAsJsonArray("edits")[0].asJsonObject
        assertEquals(28 to 41, chars(dc.getAsJsonObject("range")))
    }

    fun testUnopenedFileReadFromDiskWithCrlfAndCjkPath() {
        val dir = Files.createTempDirectory("rtlume 測試 ").toFile()
        try {
            val f = File(dir, "檔案 a.sv")
            f.writeBytes(bytes("line0\r\nline1\r\n$cjk\r\n"))
            val uri = f.toURI().toString()
            val t = initialized()
            val msg = """{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uri","diagnostics":[{"range":${range(2, 32, 45)},"message":"x"}]}}"""
            val d = json(t.serverToClient(bytes(msg))).getAsJsonObject("params").getAsJsonArray("diagnostics")[0].asJsonObject
            assertEquals(28 to 41, chars(d.getAsJsonObject("range")))
            // rewritten file (different size) is re-read
            f.writeBytes(bytes("x\r\n"))
            val msg2 = """{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uri","diagnostics":[{"range":${range(2, 32, 45)},"message":"x"}]}}"""
            val raw = bytes(msg2)
            assertSame(raw, t.serverToClient(raw)) // line 2 no longer exists: untouched
        } finally {
            dir.deleteRecursively()
        }
    }

    fun testUnreadableOrNonFileUriPassesThroughUnchanged() {
        val t = initialized()
        val a = bytes("""{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"file:///nonexistent/zzz.sv","diagnostics":[{"range":${range(0, 30, 45)},"message":"x"}]}}""")
        assertSame(a, t.serverToClient(a))
        val b = bytes("""{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"http://x/y.sv","diagnostics":[{"range":${range(0, 30, 45)},"message":"x"}]}}""")
        assertSame(b, t.serverToClient(b))
    }

    fun testDidChangeFullTextUpdatesConversionText() {
        val t = initialized()
        open(t, uriA, "$emo\n", 1)
        t.clientToServer(bytes("""{"jsonrpc":"2.0","method":"textDocument/didChange","params":{"textDocument":{"uri":"$uriA","version":2},"contentChanges":[{"text":${esc("${"a".repeat(60)}\n")}}]}}"""))
        val msg = """{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uriA","diagnostics":[{"range":${range(0, 32, 45)},"message":"x"}]}}"""
        val d = json(t.serverToClient(bytes(msg))).getAsJsonObject("params").getAsJsonArray("diagnostics")[0].asJsonObject
        assertEquals(32 to 45, chars(d.getAsJsonObject("range")))
    }

    fun testDidChangeIncrementalRangeThrows() {
        val t = initialized()
        open(t, uriA, "$emo\n", 1)
        val raw = bytes("""{"jsonrpc":"2.0","method":"textDocument/didChange","params":{"textDocument":{"uri":"$uriA","version":2},"contentChanges":[{"range":${range(0, 26, 41)},"text":"a溫b"}]}}""")
        try {
            t.clientToServer(raw)
            fail("expected IllegalStateException for an incremental didChange")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!, e.message!!.contains("Full text sync") && e.message!!.contains("incremental"))
        }
    }

    fun testPublishDiagnosticsOldVersionUsesOldText() {
        val t = initialized()
        open(t, uriA, "$emo\n", 1)
        t.clientToServer(bytes("""{"jsonrpc":"2.0","method":"textDocument/didChange","params":{"textDocument":{"uri":"$uriA","version":2},"contentChanges":[{"text":${esc("${"a".repeat(60)}\n")}}]}}"""))
        fun diag(v: String) = bytes("""{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uriA"$v,"diagnostics":[{"range":${range(0, 30, 45)},"message":"x"}]}}""")
        fun start(b: ByteArray) = json(b).getAsJsonObject("params").getAsJsonArray("diagnostics")[0].asJsonObject
            .getAsJsonObject("range").getAsJsonObject("start").get("character").asInt
        assertEquals(26, start(t.serverToClient(diag(""","version":1"""))))
        // latest text is ASCII: unchanged
        assertEquals(30, start(t.serverToClient(diag(""","version":2"""))))
        assertEquals(30, start(t.serverToClient(diag(""))))
        assertEquals(30, start(t.serverToClient(diag(""","version":99"""))))
    }

    fun testPositionEncodingUtf16DisablesEverything() {
        val t = initialized("""{"capabilities":{"positionEncoding":"utf-16","textDocumentSync":2}}""")
        assertTrue(t.isDisabled)
        open(t, uriA, "$emo\n")
        val msg = bytes("""{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uriA","diagnostics":[{"range":${range(0, 30, 45)},"message":"x"}]}}""")
        assertSame(msg, t.serverToClient(msg))
        val req = bytes("""{"jsonrpc":"2.0","id":2,"method":"textDocument/hover","params":{"textDocument":{"uri":"$uriA"},"position":{"line":0,"character":26}}}""")
        assertSame(req, t.clientToServer(req))
    }

    fun testTextDocumentSyncIntegerRewrittenToFull() {
        val t = LspPositionTranscoder()
        t.clientToServer(bytes("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}"""))
        val out = json(t.serverToClient(bytes("""{"jsonrpc":"2.0","id":1,"result":{"capabilities":{"textDocumentSync":2,"hoverProvider":true}}}""")))
        val caps = out.getAsJsonObject("result").getAsJsonObject("capabilities")
        assertEquals(1, caps.get("textDocumentSync").asInt)
        assertTrue(caps.get("hoverProvider").asBoolean)
        assertTrue(t.isEnabled)
    }

    fun testTextDocumentSyncObjectRewrittenToFull() {
        val t = LspPositionTranscoder()
        t.clientToServer(bytes("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}"""))
        val out = json(t.serverToClient(bytes("""{"jsonrpc":"2.0","id":1,"result":{"capabilities":{"textDocumentSync":{"openClose":true,"change":2,"save":{}}}}}""")))
        val sync = out.getAsJsonObject("result").getAsJsonObject("capabilities").getAsJsonObject("textDocumentSync")
        assertEquals(1, sync.get("change").asInt)
        assertTrue(sync.get("openClose").asBoolean)
    }

    fun testNoChangeReturnsSameArray() {
        val t = LspPositionTranscoder()
        val init = bytes("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
        assertSame(init, t.clientToServer(init))
        val resp = bytes("""{"jsonrpc":"2.0","id":1,"result":{"capabilities":{"textDocumentSync":1}}}""")
        assertSame(resp, t.serverToClient(resp))
        open(t, uriA, "abc\n")
        val ascii = bytes("""{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uriA","diagnostics":[{"range":${range(0, 1, 2)},"message":"x"}]}}""")
        assertSame(ascii, t.serverToClient(ascii))
    }

    fun testNonJsonPassesThroughWithoutException() {
        val t = initialized()
        val junk = bytes("not json {")
        assertSame(junk, t.serverToClient(junk))
        assertSame(junk, t.clientToServer(junk))
    }

    fun testMessagesBeforeInitializeResponsePassThrough() {
        val t = LspPositionTranscoder()
        val a = bytes("""{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uriA","diagnostics":[{"range":${range(0, 30, 45)},"message":"x"}]}}""")
        assertSame(a, t.serverToClient(a))
        assertFalse(t.isEnabled)
    }

    fun testCancelRequestDropsPendingEntry() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        t.clientToServer(bytes("""{"jsonrpc":"2.0","id":5,"method":"textDocument/inlayHint","params":{"textDocument":{"uri":"$uriA"},"range":${range(0, 0, 50)}}}"""))
        t.clientToServer(bytes("""{"jsonrpc":"2.0","method":"${'$'}/cancelRequest","params":{"id":5}}"""))
        val resp = bytes("""{"jsonrpc":"2.0","id":5,"result":[{"position":{"line":0,"character":30},"label":"x"}]}""")
        assertSame(resp, t.serverToClient(resp))
    }

    fun testPositionEncodingUtf8KeepsConversionAndFullSyncRewrite() {
        val t = LspPositionTranscoder()
        t.clientToServer(bytes("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}"""))
        val out = json(t.serverToClient(bytes("""{"jsonrpc":"2.0","id":1,"result":{"capabilities":{"positionEncoding":"utf-8","textDocumentSync":2},"serverInfo":{"name":"slang-server","version":"0.3.0"}}}""")))
        assertTrue(t.isEnabled)
        assertEquals(1, out.getAsJsonObject("result").getAsJsonObject("capabilities").get("textDocumentSync").asInt)
        open(t, uriA, "$emo\n")
        val msg = """{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uriA","diagnostics":[{"range":${range(0, 30, 45)},"message":"x"}]}}"""
        val d = json(t.serverToClient(bytes(msg))).getAsJsonObject("params").getAsJsonArray("diagnostics")[0].asJsonObject
        assertEquals(26 to 41, chars(d.getAsJsonObject("range")))
    }

    fun testPositionEncodingUnsupportedValueDisables() {
        for (v in listOf(""""utf-32"""", "8", """{"a":1}""")) {
            val t = initialized("""{"capabilities":{"positionEncoding":$v,"textDocumentSync":2}}""")
            assertTrue(v, t.isDisabled)
            assertFalse(v, t.isEnabled)
            open(t, uriA, "$emo\n")
            val msg = bytes("""{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uriA","diagnostics":[{"range":${range(0, 30, 45)},"message":"x"}]}}""")
            assertSame(v, msg, t.serverToClient(msg))
        }
    }

    fun testPositionEncodingAbsentEnables() {
        val t = initialized("""{"capabilities":{"textDocumentSync":2}}""")
        assertTrue(t.isEnabled)
        assertFalse(t.isDisabled)
    }

    fun testPositionEncodingJsonNullEnables() {
        val t = initialized("""{"capabilities":{"positionEncoding":null,"textDocumentSync":2}}""")
        assertTrue(t.isEnabled)
        assertFalse(t.isDisabled)
    }

    fun testRewrittenMessageKeepsNullMembers() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        val msg = """{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uriA","version":null,"diagnostics":[{"range":${range(0, 30, 45)},"message":"x","data":null}]}}"""
        val p = json(t.serverToClient(bytes(msg))).getAsJsonObject("params")
        val d = p.getAsJsonArray("diagnostics")[0].asJsonObject
        assertEquals(26 to 41, chars(d.getAsJsonObject("range"))) // really rewritten
        assertTrue(p.has("version") && p.get("version").isJsonNull)
        assertTrue(d.has("data") && d.get("data").isJsonNull)
    }

    fun testMalformedShapesPassThroughWithoutException() {
        val t = initialized()
        val msgs = listOf(
            """{"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":"oops"}}""",
            """{"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":[1]}}""",
            """{"jsonrpc":"2.0","method":"textDocument/didChange","params":{"textDocument":5,"contentChanges":[{"text":"a"}]}}""",
            """{"jsonrpc":"2.0","method":"textDocument/didClose","params":{"textDocument":null}}""",
        )
        for (m in msgs) {
            val raw = bytes(m)
            assertSame(m, raw, t.clientToServer(raw))
        }
    }

    fun testClientRequestRangeConvertedAtBothEnds() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        val req = """{"jsonrpc":"2.0","id":4,"method":"textDocument/inlayHint","params":{"textDocument":{"uri":"$uriA"},"range":${range(0, 26, 41)}}}"""
        val out = json(t.clientToServer(bytes(req)))
        assertEquals(30 to 45, chars(out.getAsJsonObject("params").getAsJsonObject("range")))
    }

    fun testTwoByteUtf8CharsInDiagnostic() {
        val t = initialized()
        open(t, uriA, "µ°éΩab\n") // u16 4 = byte 8
        val msg = """{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uriA","diagnostics":[{"range":${range(0, 8, 10)},"message":"x"}]}}"""
        val d = json(t.serverToClient(bytes(msg))).getAsJsonObject("params").getAsJsonArray("diagnostics")[0].asJsonObject
        assertEquals(4 to 6, chars(d.getAsJsonObject("range")))
        val req = """{"jsonrpc":"2.0","id":2,"method":"textDocument/hover","params":{"textDocument":{"uri":"$uriA"},"position":{"line":0,"character":4}}}"""
        assertEquals(8, json(t.clientToServer(bytes(req))).getAsJsonObject("params").getAsJsonObject("position").get("character").asInt)
    }

    fun testDidCloseFallsBackToDiskText() {
        val dir = Files.createTempDirectory("rtlume-close-").toFile()
        try {
            val f = File(dir, "a.sv")
            f.writeBytes(bytes("$cjk\n"))
            val uri = f.toURI().toString()
            val t = initialized()
            open(t, uri, "${"a".repeat(60)}\n") // open text differs from disk
            val msg = """{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uri","diagnostics":[{"range":${range(0, 32, 45)},"message":"x"}]}}"""
            val raw = bytes(msg)
            assertSame(raw, t.serverToClient(raw)) // open ASCII text: unchanged
            t.clientToServer(bytes("""{"jsonrpc":"2.0","method":"textDocument/didClose","params":{"textDocument":{"uri":"$uri"}}}"""))
            val d = json(t.serverToClient(bytes(msg))).getAsJsonObject("params").getAsJsonArray("diagnostics")[0].asJsonObject
            assertEquals(28 to 41, chars(d.getAsJsonObject("range"))) // disk text now
        } finally {
            dir.deleteRecursively()
        }
    }

    fun testServerRequestResponseConvertedToBytes() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        t.serverToClient(bytes("""{"jsonrpc":"2.0","id":"r1","method":"custom/ask","params":{"textDocument":{"uri":"$uriA"}}}"""))
        val resp = """{"jsonrpc":"2.0","id":"r1","result":{"position":{"line":0,"character":26}}}"""
        val out = json(t.clientToServer(bytes(resp)))
        assertEquals(30, out.getAsJsonObject("result").getAsJsonObject("position").get("character").asInt)
        // consumed: same id again is left untouched
        val again = bytes(resp)
        assertSame(again, t.clientToServer(again))
    }

    fun testServerCancelRequestDropsPendingServerRequest() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        t.serverToClient(bytes("""{"jsonrpc":"2.0","id":"r2","method":"custom/ask","params":{"textDocument":{"uri":"$uriA"}}}"""))
        t.serverToClient(bytes("""{"jsonrpc":"2.0","method":"${'$'}/cancelRequest","params":{"id":"r2"}}"""))
        val resp = bytes("""{"jsonrpc":"2.0","id":"r2","result":{"position":{"line":0,"character":26}}}""")
        assertSame(resp, t.clientToServer(resp))
    }

    fun testCodeLensResponseRangeConvertedAndCommandUntouched() {
        val t = initialized()
        open(t, uriA, "module x;\n/* 中文 */ module top(input logic a);\n")
        t.clientToServer(bytes("""{"jsonrpc":"2.0","id":12,"method":"textDocument/codeLens","params":{"textDocument":{"uri":"$uriA"}}}"""))
        val cmd = """{"title":"Go to Instantiation","command":"slang.activateInstance","arguments":[{"hierPath":"top.u0","interactionSource":2}]}"""
        val resp = """{"jsonrpc":"2.0","id":12,"result":[{"range":${range(1, 20, 23)},"command":$cmd}]}"""
        val lens = json(t.serverToClient(bytes(resp))).getAsJsonArray("result")[0].asJsonObject
        assertEquals(16 to 19, chars(lens.getAsJsonObject("range")))
        assertEquals(JsonParser.parseString(cmd), lens.get("command"))
    }

    fun testHoverResponseRangeConvertedBackToUtf16() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        t.clientToServer(bytes("""{"jsonrpc":"2.0","id":11,"method":"textDocument/hover","params":{"textDocument":{"uri":"$uriA"},"position":{"line":0,"character":26}}}"""))
        val resp = """{"jsonrpc":"2.0","id":11,"result":{"contents":{"kind":"markdown","value":"v"},"range":${range(0, 30, 45)}}}"""
        val r = json(t.serverToClient(bytes(resp))).getAsJsonObject("result")
        assertEquals(26 to 41, chars(r.getAsJsonObject("range")))
    }

    fun testNestedLocationWithoutVersionInheritsDiagnosticsVersion() {
        val t = initialized()
        open(t, uriA, "$emo\n", 1)
        t.clientToServer(bytes("""{"jsonrpc":"2.0","method":"textDocument/didChange","params":{"textDocument":{"uri":"$uriA","version":2},"contentChanges":[{"text":${esc("${"a".repeat(60)}\n")}}]}}"""))
        // relatedInformation location has the same uri but no version: it must use version 1 (emoji text) too
        val msg = """{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uriA","version":1,"diagnostics":[{"range":${range(0, 30, 45)},"message":"x","relatedInformation":[{"location":{"uri":"$uriA","range":${range(0, 30, 45)}},"message":"y"}]}]}}"""
        val d = json(t.serverToClient(bytes(msg))).getAsJsonObject("params").getAsJsonArray("diagnostics")[0].asJsonObject
        assertEquals(26 to 41, chars(d.getAsJsonObject("range")))
        val rel = d.getAsJsonArray("relatedInformation")[0].asJsonObject.getAsJsonObject("location")
        assertEquals(26 to 41, chars(rel.getAsJsonObject("range")))
    }

    // ---- Darkfield-owned objects are skipped (positions already UTF-16) ----

    private fun item(label: String, data: String?, src: String? = null, l: Int = 0, a: Int = 30, b: Int = 45) =
        """{"label":"$label",${if (data != null) "\"data\":$data," else ""}${if (src != null) "\"source\":\"$src\"," else ""}"textEdit":{"range":${range(l, a, b)},"newText":"n"}}"""

    private fun completion(t: LspPositionTranscoder, id: Int, result: String): JsonObject {
        t.clientToServer(bytes("""{"jsonrpc":"2.0","id":$id,"method":"textDocument/completion","params":{"textDocument":{"uri":"$uriA"},"position":{"line":0,"character":26}}}"""))
        return json(t.serverToClient(bytes("""{"jsonrpc":"2.0","id":$id,"result":$result}""")))
    }

    private fun itemChars(items: com.google.gson.JsonArray, i: Int) =
        chars(items[i].asJsonObject.getAsJsonObject("textEdit").getAsJsonObject("range"))

    fun testDarkfieldDiagnosticSkippedIncludingRelatedInformation() {
        val t = initialized()
        open(t, uriA, "\n$emo\n")
        open(t, uriB, "$cjk\n")
        val msg = """{"jsonrpc":"2.0","method":"textDocument/publishDiagnostics","params":{"uri":"$uriA","diagnostics":[
            {"range":${range(1, 30, 45)},"message":"slang"},
            {"source":"darkfield","range":${range(1, 30, 45)},"message":"df","relatedInformation":[{"location":{"uri":"$uriB","range":${range(0, 32, 45)}},"message":"y"}]}]}}"""
        val ds = json(t.serverToClient(bytes(msg))).getAsJsonObject("params").getAsJsonArray("diagnostics")
        assertEquals(26 to 41, chars(ds[0].asJsonObject.getAsJsonObject("range")))
        val df = ds[1].asJsonObject
        assertEquals(30 to 45, chars(df.getAsJsonObject("range")))
        val rel = df.getAsJsonArray("relatedInformation")[0].asJsonObject.getAsJsonObject("location")
        assertEquals(32 to 45, chars(rel.getAsJsonObject("range")))
    }

    fun testDarkfieldCompletionItemSkippedInArrayResponse() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        val out = completion(t, 21, "[${item("s", null)},${item("d", """{"darkfield":true}""")}]")
        val items = out.getAsJsonArray("result")
        assertEquals(26 to 41, itemChars(items, 0))
        assertEquals(30 to 45, itemChars(items, 1))
    }

    fun testDarkfieldCompletionItemSkippedInItemsObjectResponse() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        val out = completion(t, 22, """{"isIncomplete":false,"items":[${item("d", """{"darkfield":true,"x":1}""")},${item("s", """{"other":1}""")}]}""")
        val items = out.getAsJsonObject("result").getAsJsonArray("items")
        assertEquals(30 to 45, itemChars(items, 0))
        assertEquals(26 to 41, itemChars(items, 1))
    }

    fun testDarkfieldLookalikesAreStillConverted() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        val edit = """"textEdit":{"range":${range(0, 30, 45)},"newText":"n"}"""
        val lookalikes = linkedMapOf(
            "data.darkfield=false" to """"data":{"darkfield":false}""",
            "data.darkfield=\"true\"" to """"data":{"darkfield":"true"}""",
            "data.darkfield=1" to """"data":{"darkfield":1}""",
            "data.darkfield=[true]" to """"data":{"darkfield":[true]}""",
            "data.darkfield=null" to """"data":{"darkfield":null}""",
            "data.darkfield={}" to """"data":{"darkfield":{}}""",
            "data=\"darkfield\"" to """"data":"darkfield"""",
            "data=[true]" to """"data":[true]""",
            "data=null" to """"data":null""",
            "data.x.darkfield=true (nested)" to """"data":{"x":{"darkfield":true}}""",
            "top-level darkfield=true" to """"darkfield":true""",
            "source=slang" to """"source":"slang"""",
            "source=Darkfield" to """"source":"Darkfield"""",
            "source=darkfield-x" to """"source":"darkfield-x"""",
            "source=not-darkfield" to """"source":"not-darkfield"""",
            "source=true" to """"source":true""",
            "source={name:darkfield}" to """"source":{"name":"darkfield"}""",
        )
        val all = lookalikes.values.map { """{"label":"l",$it,$edit}""" }
        val items = completion(t, 23, "[${all.joinToString(",")}]").getAsJsonArray("result")
        lookalikes.keys.forEachIndexed { i, name -> assertEquals(name, 26 to 41, itemChars(items, i)) }
    }

    fun testCodeActionRequestSkipsDarkfieldDiagnosticButConvertsRange() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        val req = """{"jsonrpc":"2.0","id":25,"method":"textDocument/codeAction","params":{"textDocument":{"uri":"$uriA"},"range":${range(0, 26, 41)},"context":{"diagnostics":[
            {"range":${range(0, 26, 41)},"message":"slang"},
            {"source":"darkfield","range":${range(0, 26, 41)},"message":"df"}]}}}"""
        val p = json(t.clientToServer(bytes(req))).getAsJsonObject("params")
        assertEquals(30 to 45, chars(p.getAsJsonObject("range")))
        val ds = p.getAsJsonObject("context").getAsJsonArray("diagnostics")
        assertEquals(30 to 45, chars(ds[0].asJsonObject.getAsJsonObject("range")))
        assertEquals(26 to 41, chars(ds[1].asJsonObject.getAsJsonObject("range")))
    }

    fun testOnlyDarkfieldItemsReturnsSameArray() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        t.clientToServer(bytes("""{"jsonrpc":"2.0","id":27,"method":"textDocument/completion","params":{"textDocument":{"uri":"$uriA"},"position":{"line":0,"character":26}}}"""))
        val resp = bytes("""{"jsonrpc":"2.0","id":27,"result":[${item("d", """{"darkfield":true}""")},${item("e", null, "darkfield")}]}""")
        assertSame(resp, t.serverToClient(resp))
    }

    /**
     * Darkfield completion items sent by the IDE as `completionItem/resolve` are forwarded by the proxy to slang, which
     * answers with an item that has no `data.darkfield` marker but whose textEdit is still UTF-16. The resolve request
     * params are the item itself (no `textDocument`), so no URI is recorded and the response must pass through as is.
     * The contrast case: the same columns in a `textDocument/completion` response are byte columns and are converted.
     * A real IDE resolve request carries the Darkfield item's `data.darkfield` (the request side marks it to be skipped);
     * this test's resolve request deliberately has no marker and relies only on "no URI" to be skipped, so it is
     * stricter than the real situation.
     */
    fun testResolveResponseWithoutUriIsNotConvertedWhileCompletionResponseIs() {
        val t = initialized()
        open(t, uriA, "$emo\n")
        t.clientToServer(bytes("""{"jsonrpc":"2.0","id":12,"method":"textDocument/completion","params":{"textDocument":{"uri":"$uriA"},"position":{"line":0,"character":26}}}"""))
        val compResp = """{"jsonrpc":"2.0","id":12,"result":{"isIncomplete":false,"items":[{"label":"s","textEdit":{"range":${range(0, 30, 45)},"newText":"s"}}]}}"""
        val item = json(t.serverToClient(bytes(compResp))).getAsJsonObject("result").getAsJsonArray("items")[0].asJsonObject
        assertEquals("same document, byte columns of a completion response are converted", 26 to 41, chars(item.getAsJsonObject("textEdit").getAsJsonObject("range")))

        // The IDE resolves after it has received the completion response, so a "last seen URI" is available here and
        // a transcoder that fell back to it would convert below. Column 26 is u16 of the name, byte 30; the resolve
        // response carries u16 columns, so a conversion would be observable.
        // A second completion request (id 13, same uriA) is left unanswered so it is still pending during the resolve.
        // It blocks an implementation that, lacking a URI, borrows the URI of a request that is still awaiting a response.
        t.clientToServer(bytes("""{"jsonrpc":"2.0","id":13,"method":"textDocument/completion","params":{"textDocument":{"uri":"$uriA"},"position":{"line":0,"character":26}}}"""))
        val resolveReq = bytes("""{"jsonrpc":"2.0","id":11,"method":"completionItem/resolve","params":{"label":"df_item","textEdit":{"range":${range(0, 26, 41)},"newText":"df_item"}}}""")
        assertSame(resolveReq, t.clientToServer(resolveReq))
        val resolveResp = bytes("""{"jsonrpc":"2.0","id":11,"result":{"label":"df_item","textEdit":{"range":${range(0, 26, 41)},"newText":"df_item"}}}""")
        assertSame("resolve response has no URI context, must be forwarded unchanged", resolveResp, t.serverToClient(resolveResp))
    }
}
