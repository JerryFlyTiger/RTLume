package dev.rtlume.lsp

import com.google.gson.JsonParser
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.testFramework.PlatformTestUtil
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import java.nio.file.Files
import java.nio.file.Path

/**
 * PLAN.md M12-3 D2: a python3 stdio fake server (`fake-lsp/stdio_fake_server.py`, scripted by `scenario.json`)
 * that, unlike the socket-based [RtlumeFakeLspServer], goes through the real position transcoder
 * ([dev.rtlume.lsp.encoding.LspPositionTranscoder], wired into the StdIO branch of
 * [RtlumeLspClientDescriptor.startServerProcess]). It pins the Darkfield skip rule end to end: a mixed
 * response holds slang objects (UTF-8 byte columns, converted) and Darkfield objects (UTF-16, left alone)
 * on the same line after CJK/emoji text.
 */
class RtlumeStdioFakeServerDarkfieldTest : RtlumeHeavyLspTestCase() {

    // A final field on purpose: UsefulTestCase.clearFields nulls every non-final reference field in
    // super.tearDown(), which would make the cleanup in our own tearDown depend on when it reads it.
    private val createdDirs = mutableListOf<Path>()
    private val serverDir get() = createdDirs.single()

    private val text = "/* 溫度😀 */ wire abc_one; wire abc_two;\n"
    private val oneUtf16 = text.indexOf("abc_one")
    private val twoUtf16 = text.indexOf("abc_two")
    private val oneEnd16 = oneUtf16 + "abc_one".length
    private val twoEnd16 = twoUtf16 + "abc_two".length

    private fun byteCol(utf16: Int) = text.substring(0, utf16).toByteArray(Charsets.UTF_8).size

    private fun range(start: Int, end: Int) =
        """{"start":{"line":0,"character":$start},"end":{"line":0,"character":$end}}"""

    override fun setUp() {
        super.setUp()
        val dir = Files.createTempDirectory("rtlume-stdio-fake")
        createdDirs.add(dir)
        // No try/catch needed: UsefulTestCase runs tearDown even when setUp throws, and tearDown deletes createdDirs.
        val script = dir.resolve("stdio_fake_server.py")
        val stream = javaClass.getResourceAsStream("/fake-lsp/stdio_fake_server.py")
            ?: error("missing test resource fake-lsp/stdio_fake_server.py")
        stream.use { Files.copy(it, script) }
        assertTrue("could not make the fake server executable", script.toFile().setExecutable(true))

        // Sanity: the fixture must actually have different UTF-16 and byte columns.
        assertTrue(byteCol(oneUtf16) > oneUtf16)

        // slang objects carry byte columns, Darkfield objects UTF-16 columns.
        val scenario = """
            {
              "capabilities": {
                "textDocumentSync": {"openClose": true, "change": 1},
                "completionProvider": {"triggerCharacters": [".", "\""]}
              },
              "diagnostics": [
                {"range": ${range(byteCol(oneUtf16), byteCol(oneEnd16))}, "severity": 1, "source": "slang", "message": "slang-diag"},
                {"range": ${range(twoUtf16, twoEnd16)}, "severity": 1, "source": "darkfield", "message": "darkfield-diag"}
              ],
              "completion": {"isIncomplete": false, "items": [
                {"label": "df_item", "data": {"darkfield": true},
                 "textEdit": {"range": ${range(oneUtf16, oneEnd16)}, "newText": "df_item"}},
                {"label": "slang_item",
                 "textEdit": {"range": ${range(byteCol(twoUtf16), byteCol(twoEnd16))}, "newText": "slang_item"}}
              ]}
            }
        """.trimIndent()
        Files.writeString(dir.resolve("scenario.json"), scenario)

        val scriptPath = script.toAbsolutePath().toString()
        RtlumeLspIntegrationProvider.testDescriptorFactory = { project -> RtlumeLspClientDescriptor(project, scriptPath) }
    }

    override fun tearDown() {
        try {
            // Base stops the client (graceful shutdown/exit to the fake server).
            super.tearDown()
        } finally {
            RtlumeLspIntegrationProvider.testDescriptorFactory = null
            for (dir in createdDirs) {
                FileUtil.delete(dir.toFile())
                check(!Files.exists(dir)) { "fake server temp dir was not deleted: $dir" }
            }
        }
    }

    private fun openFixture() = myFixture.addFileToProject("darkfield_mix.sv", text).also {
        myFixture.configureFromExistingVirtualFile(it.virtualFile)
        openFileAndWaitForLspClient(it.virtualFile)
        // Guards the `commandLine()` match on stdio_fake_server.py in RtlumeHeavyLspTestCase.lspChildProcesses: if
        // commandLine() did not carry the script path, the tearDown leak check would silently see nothing. On the
        // Linux CI this is what verifies the assumption "Linux commandLine() contains the script path".
        assertTrue(
            "lspChildProcesses() found no stdio_fake_server.py process; the leak check would be blind " +
                "(commandLine() of a python script process does not contain the script path on this OS?)",
            lspChildProcesses().isNotEmpty(),
        )
    }

    fun testMixedDiagnosticsEachCoverExactlyTheirIdentifier() {
        openFixture()
        // Both messages must be present; a wrong conversion would shift the ranges, not remove them.
        PlatformTestUtil.waitWithEventsDispatching(
            "expected both diagnostics as highlights, have ${myFixture.doHighlighting().map { it.description }}",
            { myFixture.doHighlighting().mapNotNull { it.description }.toSet().containsAll(listOf("slang-diag", "darkfield-diag")) },
            30,
        )
        val doc = myFixture.editor.document.text
        val byMessage = myFixture.doHighlighting().filter { it.description != null }
            .associate { it.description!! to doc.substring(it.startOffset, it.endOffset) }
        assertEquals("abc_one", byMessage["slang-diag"])
        assertEquals("abc_two", byMessage["darkfield-diag"])
    }

    private fun completionItems(uri: String): List<CompletionItem> {
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        val result = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.completion(CompletionParams(TextDocumentIdentifier(uri), Position(0, oneUtf16)))
        } ?: error("completion request returned null")
        return if (result.isLeft) result.left else result.right.items
    }

    private fun fileUri(file: VirtualFile): String =
        LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java)
            .first().descriptor.getFileUri(file)

    fun testMixedCompletionItemsBothEndUpAsUtf16Ranges() {
        val psi = openFixture()
        val items = completionItems(fileUri(psi.virtualFile)).associateBy { it.label }
        val df = items["df_item"]!!.textEdit.left.range
        val slang = items["slang_item"]!!.textEdit.left.range
        assertEquals(Position(0, oneUtf16) to Position(0, oneEnd16), df.start to df.end)
        assertEquals(Position(0, twoUtf16) to Position(0, twoEnd16), slang.start to slang.end)
    }

    /**
     * KNOWN LIMITATION (PLAN.md M12-2 known limitation 2): the transcoder converts the completion request's
     * `position` to UTF-8 *bytes* for the whole proxy, but Darkfield's analyzer reads it as UTF-16. This test
     * pins the current behaviour (byte column). Once Darkfield unifies positions, flip the assertion to
     * the UTF-16 column.
     */
    fun testKnownLimitationCompletionRequestPositionIsSentAsByteColumn() {
        val psi = openFixture()
        completionItems(fileUri(psi.virtualFile))
        val received = Files.readAllLines(serverDir.resolve("received.jsonl")).filter { it.isNotBlank() }
            .map { JsonParser.parseString(it).asJsonObject }
        val req = received.firstOrNull { it.get("method")?.asString == "textDocument/completion" }
            ?: error("fake server never received textDocument/completion; received: ${received.map { it.get("method") }}")
        val character = req.getAsJsonObject("params").getAsJsonObject("position").get("character").asInt
        assertTrue(byteCol(oneUtf16) != oneUtf16)
        assertEquals("known limitation: position.character is the UTF-8 byte column", byteCol(oneUtf16), character)
    }
}
