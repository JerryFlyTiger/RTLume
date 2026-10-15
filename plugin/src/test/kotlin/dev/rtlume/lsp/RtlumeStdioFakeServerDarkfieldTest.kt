package dev.rtlume.lsp

import com.google.gson.JsonParser
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.testFramework.PlatformTestUtil
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * PLAN.md M12-3 D2: a python3 stdio fake server (`fake-lsp/stdio_fake_server.py`, scripted by `scenario.json`)
 * that, unlike the socket-based [RtlumeFakeLspServer], goes through the real position transcoder
 * ([dev.rtlume.lsp.encoding.LspPositionTranscoder], wired into the StdIO branch of
 * [RtlumeLspClientDescriptor.startServerProcess]). It pins the Darkfield skip rule end to end: a mixed
 * response holds slang objects (UTF-8 byte columns, converted) and Darkfield objects (UTF-16, left alone)
 * on the same line after CJK/emoji text.
 */
class RtlumeStdioFakeServerDarkfieldTest : RtlumeHeavyLspTestCase() {

    // No per-test state held in fields: UsefulTestCase.clearFields nulls every non-final reference field in
    // super.tearDown(). The shared directory lives in the companion object, which clearFields does not touch.
    private val serverDir: Path get() = SharedServer.get().dir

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
        // One warmed-up copy of the script for the whole JVM (see SharedServer); each test only rewrites the
        // scenario and starts from an empty received.jsonl, neither of which is an exec.
        val shared = SharedServer.get()
        Files.deleteIfExists(shared.dir.resolve("received.jsonl"))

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
        Files.writeString(shared.dir.resolve("scenario.json"), scenario)

        val scriptPath = shared.script.toString()
        RtlumeLspIntegrationProvider.testDescriptorFactory = { project -> RtlumeLspClientDescriptor(project, scriptPath) }
    }

    override fun tearDown() {
        try {
            // Base stops the client (graceful shutdown/exit to the fake server).
            super.tearDown()
        } finally {
            RtlumeLspIntegrationProvider.testDescriptorFactory = null
        }
    }

    /**
     * JVM-wide copy of the fake server script. macOS assesses every newly created executable on its first exec;
     * a per-test copy is suspected (not proven) of stalling inside the 30 s client wait under load. So the script
     * is copied once and exec'd once (bounded warm-up) instead of once per test: a defence, not a verified fix.
     * The script finds `scenario.json` and `received.jsonl` next to itself; tests rewrite those. It reads
     * `scenario.json` only when it starts, so rewriting it after the server is up has no effect. A failed
     * warm-up is cached too.
     */
    private class SharedServer private constructor() {
        val dir: Path = Files.createTempDirectory("rtlume-stdio-fake").toFile().canonicalFile.toPath()
        val script: Path = dir.resolve("stdio_fake_server.py")

        init {
            Runtime.getRuntime().addShutdownHook(Thread { dir.toFile().deleteRecursively() })
            val stream = RtlumeStdioFakeServerDarkfieldTest::class.java.getResourceAsStream("/fake-lsp/stdio_fake_server.py")
                ?: error("missing test resource fake-lsp/stdio_fake_server.py")
            stream.use { Files.copy(it, script) }
            check(script.toFile().setExecutable(true)) { "could not make the fake server executable" }
            // The script loads scenario.json on start, so it needs one; it exits on stdin EOF (measured ~0.4 s).
            Files.writeString(dir.resolve("scenario.json"), "{}")
            val p = ProcessBuilder(script.toString())
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
            if (!p.waitFor(5, TimeUnit.MINUTES)) {
                p.destroyForcibly()
                error("warm-up exec of $script did not finish in 5 min (macOS exec assessment stuck?)")
            }
            check(p.exitValue() == 0) { "warm-up exec of $script exited ${p.exitValue()}, expected 0" }
            Files.deleteIfExists(dir.resolve("received.jsonl"))
        }

        companion object {
            private val instance: Result<SharedServer> by lazy { runCatching { SharedServer() } }

            fun get(): SharedServer = instance.getOrThrow()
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
        // received.jsonl is shared across tests (append mode): exactly one initialize proves it holds only this
        // test's server, so a stale completion record from an earlier test cannot stand in for a missing one.
        assertEquals(
            "received.jsonl must hold only this test's session; methods: ${received.map { it.get("method") }}",
            1,
            received.count { it.get("method")?.asString == "initialize" },
        )
        val req = received.firstOrNull { it.get("method")?.asString == "textDocument/completion" }
            ?: error("fake server never received textDocument/completion; received: ${received.map { it.get("method") }}")
        val character = req.getAsJsonObject("params").getAsJsonObject("position").get("character").asInt
        assertTrue(byteCol(oneUtf16) != oneUtf16)
        assertEquals("known limitation: position.character is the UTF-8 byte column", byteCol(oneUtf16), character)
    }
}
