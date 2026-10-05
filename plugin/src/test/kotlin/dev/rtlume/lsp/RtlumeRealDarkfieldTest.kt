package dev.rtlume.lsp

import com.google.gson.Gson
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.util.getLsp4jPosition
import com.intellij.testFramework.JUnit38AssumeSupportRunner
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectSettings
import dev.rtlume.settings.RtlumeSettings
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.Assume
import org.junit.runner.RunWith
import java.io.File

/**
 * PLAN.md M12-3 D3: end-to-end against the real `darkfield-lsp` (which wraps slang-server) through the production
 * path (settings -> [RtlumeDarkfieldPathResolver] -> [RtlumeLspClientDescriptor] with `darkfield` set), including
 * the position transcoder.
 *
 * The whole class is skipped when Darkfield is not available: executable `RTLUME_DARKFIELD_LSP` (default
 * `~/My_Projects/Darkfield/build/src/darkfield-lsp`) or UVM source dir `RTLUME_DARKFIELD_UVM_SRC` (default
 * `~/My_Projects/Darkfield/third_party/uvm/src`) missing. CI always skips it (Darkfield is a private repo).
 * slang-server missing still fails, same rule as the other real-server tests. `dev/check-real-server-tests.sh`
 * lists this class in `OPTIONAL_CLASSES`, so an all-skipped result does not turn the check red.
 *
 * The skip needs [JUnit38AssumeSupportRunner]: under plain JUnit3 an `Assume` failure is reported as a failure.
 * The `Assume` must come after `super.setUp()` (tearDown runs even when setUp throws, and needs `project`).
 *
 * TODO: once Darkfield marks completion items with `data.darkfield`, add a completion assertion.
 */
@RunWith(JUnit38AssumeSupportRunner::class)
class RtlumeRealDarkfieldTest : RtlumeHeavyLspTestCase() {

    override fun setUp() {
        super.setUp()
        val home = System.getProperty("user.home")
        val lsp = File(System.getenv("RTLUME_DARKFIELD_LSP") ?: "$home/My_Projects/Darkfield/build/src/darkfield-lsp")
        val uvm = File(System.getenv("RTLUME_DARKFIELD_UVM_SRC") ?: "$home/My_Projects/Darkfield/third_party/uvm/src")
        Assume.assumeTrue("darkfield-lsp not found or not executable: $lsp", lsp.isFile && lsp.canExecute())
        Assume.assumeTrue("Darkfield UVM source dir not found: $uvm", uvm.isDirectory)
        val settings = RtlumeSettings.getInstance()
        // Makes tearDown's reset observable: a second test in this class goes red if the previous one left settings behind.
        assertEquals("previous test did not clear the darkfield settings", "", settings.darkfieldLspPath)
        assertEquals("previous test did not clear the darkfield settings", "", settings.darkfieldUvmSrcPath)
        settings.darkfieldLspPath = lsp.absolutePath
        settings.darkfieldUvmSrcPath = uvm.absolutePath
    }

    override fun tearDown() {
        try {
            super.tearDown()
        } finally {
            // Always reset, also when skipped or failed. RtlumeSettings is an application service, so no field
            // of this class is involved (UsefulTestCase.clearFields nulls them in super.tearDown()).
            val settings = RtlumeSettings.getInstance()
            settings.darkfieldLspPath = ""
            settings.darkfieldUvmSrcPath = ""
        }
    }

    fun testDescriptorLaunchesDarkfieldWrappingSlangServer() {
        val file = myFixture.addFileToProject("df_launch.sv", "module df_launch;\nendmodule\n")
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        openFileAndWaitForLspClient(file.virtualFile, 60)

        val lines = lspChildProcesses().map { it.info().commandLine().orElse(it.info().command().orElse("")) }
        val darkfield = lines.filter { it.contains("darkfield-lsp") }
        assertTrue("expected a darkfield-lsp child process, have $lines", darkfield.isNotEmpty())
        assertTrue("darkfield-lsp should be started with --slang-server, have $darkfield", darkfield.any { it.contains("--slang-server") })
        assertTrue("expected a slang-server child process, have $lines", lines.any { it.contains("slang-server") && !it.contains("darkfield-lsp") })
        // The analyzer may be spawned only after darkfield-lsp is up, so wait briefly.
        PlatformTestUtil.waitWithEventsDispatching(
            "expected a darkfield-analyzer descendant within 30s, have ${lspChildProcesses().map { it.info().commandLine().orElse(it.info().command().orElse("?")) }}",
            { lspChildProcesses().any { (it.info().command().orElse("")).endsWith("/darkfield-analyzer") } },
            30,
        )
    }

    fun testCfgdb001DiagnosticAnchorsOnGetCallAfterCjkComment() {
        val text = "package pa;\n" +
            "  import uvm_pkg::*;\n" +
            "  class drv_c extends uvm_component;\n" +
            "    function void build();\n" +
            "      bit v;\n" +
            "      uvm_config_db#(int)::set(null, \"*\", \"cfg_key\", 1);\n" +
            "      /*中文*/ void'(uvm_config_db#(bit)::get(this, \"\", \"cfg_key\", v));\n" +
            "    endfunction\n" +
            "  endclass\n" +
            "endpackage\n"
        val file = myFixture.addFileToProject("df_cfgdb.sv", text)
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        openFileAndWaitForLspClient(file.virtualFile, 60)

        fun darkfieldHighlights() = myFixture.doHighlighting().filter { it.description?.contains("uvm_config_db field") == true }
        PlatformTestUtil.waitWithEventsDispatching(
            "no CFGDB-001 highlight from Darkfield within 60s, have ${myFixture.doHighlighting().map { it.description }}",
            { darkfieldHighlights().isNotEmpty() },
            60,
        )
        val doc = myFixture.editor.document.text
        val covered = darkfieldHighlights().map { doc.substring(it.startOffset, it.endOffset) }
        // Darkfield anchors CFGDB-001 at the get call (ConfigDbTypeMismatch `anchor->location`), i.e. the
        // `uvm_config_db` token, not at the field string. The CJK comment sits before it on the same line, so a
        // wrongly converted column would shift the range.
        assertEquals(listOf("uvm_config_db"), covered)
        assertEquals(doc.indexOf("uvm_config_db", doc.indexOf("/*中文*/")), darkfieldHighlights().single().startOffset)
    }

    // ---- slang regression through the darkfield-lsp proxy (PLAN.md M12-3 D3a-2) ----
    // Same shapes as the direct-slang tests: RtlumeLspIntegrationTest / RtlumeRealServerHierarchyContractTest
    // (slang.getScopes), RtlumeRealServerPositionEncodingTest (definition, hover, undeclared identifier).

    private fun client() = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()

    private fun executeCommand(command: String, vararg args: Any?): Any? =
        client().sendRequestSync(15_000) { server ->
            server.workspaceService.executeCommand(ExecuteCommandParams(command, args.toList()))
        }

    fun testSlangGetScopesThroughProxyReturnsHierarchy() {
        myFixture.addFileToProject("df_child.sv", "module df_child; logic w; endmodule\n")
        val topFile = myFixture.addFileToProject("df_top.sv", "module df_top;\n  df_child c();\nendmodule\n")
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.TOP_FILE
        RtlumeProjectSettings.getInstance(project).topFile = topFile.virtualFile.path
        myFixture.configureFromExistingVirtualFile(topFile.virtualFile)
        openFileAndWaitForLspClient(topFile.virtualFile, 60)

        PlatformTestUtil.waitWithEventsDispatching(
            "expected slang.getScopes to become non-empty through darkfield-lsp once setTopLevel was sent",
            { (executeCommand("slang.getScopes", "") as? Collection<*>)?.isNotEmpty() == true },
            60,
        )
        val rootJson = Gson().toJson(executeCommand("slang.getScopes", ""))
        assertTrue("expected an instance named 'df_top' in slang.getScopes, got: $rootJson", rootJson.contains("\"instName\":\"df_top\""))
        val childrenJson = Gson().toJson(executeCommand("slang.getScope", "df_top"))
        assertTrue("expected child instance 'c' of df_child under df_top, got: $childrenJson",
            childrenJson.contains("\"instName\":\"c\"") && childrenJson.contains("df_child"))
    }

    fun testSlangDefinitionThroughProxyLandsOnNameAfterCjkComment() {
        val text = "module df_def;\n" +
            "  logic decoy_sig;\n" +
            "  /* 宣告 */ logic real_sig;\n" +
            "  logic y;\n" +
            "  /* 註解註解 */ assign y = decoy_sig ^ real_sig;\n" +
            "endmodule\n"
        val file = myFixture.addFileToProject("df_def.sv", text)
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        openFileAndWaitForLspClient(file.virtualFile, 60)

        // Same arithmetic as RtlumeRealServerPositionEncodingTest: an untranscoded byte column would resolve decoy_sig.
        val useLine = text.lines()[4]
        val useOffset = text.indexOf(useLine) + useLine.indexOf("real_sig")
        val declOffset = text.indexOf("real_sig")
        val declLine = text.substring(0, declOffset).count { it == '\n' }
        val declCol = declOffset - (text.lastIndexOf('\n', declOffset - 1) + 1)
        assertEquals(2, declLine)
        assertEquals(17, declCol)

        val uri = client().descriptor.getFileUri(file.virtualFile)
        val position = getLsp4jPosition(myFixture.editor.document, useOffset)
        var result: List<Pair<String, Position>> = emptyList()
        PlatformTestUtil.waitWithEventsDispatching(
            "no definition answer through darkfield-lsp within 60s",
            {
                val r = client().sendRequestSync(15_000) { server ->
                    server.textDocumentService.definition(DefinitionParams(TextDocumentIdentifier(uri), position))
                }
                result = when {
                    r == null -> emptyList()
                    r.isLeft -> r.left.map { it.uri to it.range.start }
                    else -> r.right.map { it.targetUri to it.targetSelectionRange.start }
                }
                result.isNotEmpty()
            },
            60,
        )
        assertEquals("expected exactly one definition location, got $result", 1, result.size)
        assertEquals(uri, result[0].first)
        assertEquals("definition must land exactly on real_sig's declaration (line 2, col 17)", Position(declLine, declCol), result[0].second)
    }

    fun testSlangHoverThroughProxyDescribesDeclarationAfterCjkComment() {
        val text = "module df_hov;\n" +
            "  logic [3:0] decoy_sig;\n" +
            "  /* 宣告 */ logic [7:0] real_sig;\n" +
            "  logic y;\n" +
            "  /* 註解註解 */ assign y = decoy_sig ^ real_sig;\n" +
            "endmodule\n"
        val file = myFixture.addFileToProject("df_hov.sv", text)
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        openFileAndWaitForLspClient(file.virtualFile, 60)

        val useLine = text.lines()[4]
        val hoverCol = useLine.indexOf("real_sig") + 1
        val uri = client().descriptor.getFileUri(file.virtualFile)
        var hover: Hover? = null
        PlatformTestUtil.waitWithEventsDispatching(
            "no hover answer through darkfield-lsp within 60s",
            {
                hover = client().sendRequestSync(15_000) { server ->
                    server.textDocumentService.hover(HoverParams(TextDocumentIdentifier(uri), Position(4, hoverCol)))
                }
                hover != null
            },
            60,
        )
        val c = hover!!.contents
        val content = if (c.isRight) c.right.value else c.left.joinToString("\n") { if (it.isLeft) it.left else it.right.value }
        assertTrue("hover must describe real_sig, got: $content", content.contains("real_sig"))
        assertTrue("hover must show real_sig's [7:0] type, got: $content", content.contains("[7:0]"))
        assertFalse("hover must not describe the decoy, got: $content", content.contains("decoy_sig") || content.contains("[3:0]"))
    }

    fun testSlangDiagnosticThroughProxyCoversIdentifierAfterCjkComment() {
        val text = "module df_diag;\n  /* 註解😀 */ wire w_a = undef_df_x;\nendmodule\n"
        val file = myFixture.addFileToProject("df_diag.sv", text)
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        openFileAndWaitForLspClient(file.virtualFile, 60)

        val undeclared = Regex("""use of undeclared identifier '(.+)'""")
        fun slangHighlights(): List<HighlightInfo> =
            myFixture.doHighlighting().filter { undeclared.matchEntire(it.description ?: "") != null }
        PlatformTestUtil.waitWithEventsDispatching(
            "no undeclared-identifier diagnostic through darkfield-lsp within 60s, have ${myFixture.doHighlighting().map { it.description }}",
            { slangHighlights().isNotEmpty() },
            60,
        )
        val doc = myFixture.editor.document.text
        val found = slangHighlights()
        assertEquals(listOf("undef_df_x"), found.map { doc.substring(it.startOffset, it.endOffset) })
        assertEquals(doc.indexOf("undef_df_x"), found.single().startOffset)
        // No "not a Darkfield message" assertion: the matchEntire regex above already excludes Darkfield messages.
    }
}
