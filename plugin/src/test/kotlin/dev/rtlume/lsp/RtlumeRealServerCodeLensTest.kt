package dev.rtlume.lsp

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.intellij.codeInsight.codeVision.CodeVisionEntry
import com.intellij.codeInsight.codeVision.CodeVisionProvider
import com.intellij.codeInsight.codeVision.CodeVisionState
import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.codeInsight.codeVision.ui.model.TextCodeVisionEntry
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.ChooserInterceptor
import com.intellij.ui.UiInterceptors
import com.intellij.util.ui.tree.TreeUtil
import dev.rtlume.hierarchy.RtlumeHierItemTreeNode
import dev.rtlume.hierarchy.RtlumeHierarchyPanel
import dev.rtlume.project.RtlumeCompilationSource
import dev.rtlume.project.RtlumeProjectSettings
import org.eclipse.lsp4j.CodeLens
import org.eclipse.lsp4j.CodeLensParams
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import java.util.concurrent.CopyOnWriteArrayList

/**
 * PLAN.md M13-6b: codeLens against real slang-server with a design loaded (`.slang/server.json` build file), read
 * through the platform's own LspCodeVisionProvider (what the editor renders), so RTLume's `codeLensCustomizer`
 * filter and the position transcoder are both on the path. Every module declaration and instantiation line has CJK
 * text before the interesting range, where a UTF-8 byte vs UTF-16 column mix-up shows up.
 *
 * Lens kinds the server sends here: `top` has one instance (`slang.showInHierarchy`), `leaf` has two
 * (`slang.quickPick`), and every non-top module also gets Go to Instantiation (`slang.activateInstance`).
 * All three are displayed (PLAN.md M17-A2, M17-B1).
 *
 * Two tests click a quickPick lens (M17-B2): one on `leaf` with two instances, one on the `for` token of a generate-for.
 * The popup choice is made with the platform's ChooserInterceptor. After the click those two read the server's answer
 * straight through [rawLenses], so they test the server switch apart from the display. A third click test checks that
 * [displayedLenses] follows the switch, which needs [RtlumeLsp4jClient]'s refresh fix (F9, PLAN.md M17 C1).
 */
class RtlumeRealServerCodeLensTest : RtlumeHeavyLspTestCase() {

    private val subText = "/* 中文 */ module sub(input logic a);\nendmodule\n"
    private val topText = "/* 中文 */ module top;\n" +
        "  logic w;\n" +
        "  /* 中文 */ sub u_sub(.a(w));\n" +
        "  /* 中文 */ leaf u_leaf(.a(w));\n" +
        "  /* 中文 */ leaf u_leaf2(.a(w));\n" +
        "endmodule\n" +
        "/* 中文 */ module leaf(input logic a);\n" +
        "endmodule\n"

    private fun setUpDesign(): Pair<VirtualFile, VirtualFile> {
        myFixture.addFileToProject(".slang/server.json", "{\"build\":\"d.f\"}\n")
        myFixture.addFileToProject("d.f", "top.sv\nsub.sv\n")
        val top = myFixture.addFileToProject("top.sv", topText).virtualFile
        val sub = myFixture.addFileToProject("sub.sv", subText).virtualFile
        return top to sub
    }

    private fun selectedEditor(): Editor = FileEditorManager.getInstance(project).selectedTextEditor!!

    /** What the editor would show for the selected editor: range in the document plus the lens text and entry. */
    private fun displayedLenses(editor: Editor): List<Pair<TextRange, CodeVisionEntry>>? {
        // The provider class is internal to the platform, so it is found through its extension point.
        val providers = CodeVisionProvider.providersExtensionPoint.extensionList
        val found = providers.filter { it.javaClass.simpleName == "LspCodeVisionProvider" }
        assertEquals(
            "expected exactly one LspCodeVisionProvider (renamed in a platform upgrade?); providers=${providers.map { it.javaClass.name }}",
            1,
            found.size,
        )
        @Suppress("UNCHECKED_CAST")
        val provider = found.single() as CodeVisionProvider<Any?>
        val state = provider.computeCodeVision(editor, Unit)
        return (state as? CodeVisionState.Ready)?.result
    }

    private fun CodeVisionEntry.lensText(): String = (this as TextCodeVisionEntry).text

    private fun rawLenses(file: VirtualFile): List<CodeLens> {
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        return client.sendRequestSync(15_000) { languageServer ->
            languageServer.textDocumentService.codeLens(
                CodeLensParams(TextDocumentIdentifier(client.descriptor.getFileUri(file))),
            )
        }.orEmpty()
    }

    fun testAllThreeLensKindsSitOnTheirNames() {
        val (top, sub) = setUpDesign()
        myFixture.configureFromExistingVirtualFile(top)
        openFileAndWaitForLspClient(top)

        val leafDeclStart = topText.indexOf("leaf(input")
        val topDeclStart = topText.indexOf("top;")

        // The raw response has all three kinds, so the displayed list below is checked against what the server sent.
        var raw: List<CodeLens> = emptyList()
        PlatformTestUtil.waitWithEventsDispatching(
            { "server never returned a slang.showInHierarchy lens for top; raw=$raw" },
            { raw = rawLenses(top); raw.any { it.command?.command == "slang.showInHierarchy" } },
            30,
        )
        val rawCommands = raw.mapNotNull { it.command?.command }
        for (expected in listOf("slang.quickPick", "slang.activateInstance")) {
            assertTrue("expected a $expected lens for leaf in raw response, got $rawCommands", expected in rawCommands)
        }

        // What the editor shows for top.sv: showInHierarchy on `top`, Go to Instantiation and quickPick on `leaf`.
        var shown: List<Pair<TextRange, CodeVisionEntry>>? = null
        PlatformTestUtil.waitWithEventsDispatching(
            { "lenses not displayed for top.sv; shown=${shown?.map { it.first to it.second.lensText() }}" },
            { shown = displayedLenses(selectedEditor()); shown.orEmpty().size >= 3 },
            30,
        )
        // Two lenses share the `leaf` range, so the text breaks the tie.
        val topShown = shown!!.sortedWith(compareBy({ it.first.startOffset }, { it.second.lensText() }))
        val leafRange = TextRange(leafDeclStart, leafDeclStart + "leaf".length)
        assertEquals(
            "expected showInHierarchy (top), Go to Instantiation and quickPick (leaf), got ${topShown.map { it.first to it.second.lensText() }}",
            listOf(TextRange(topDeclStart, topDeclStart + "top".length), leafRange, leafRange),
            topShown.map { it.first },
        )
        assertEquals(listOf("top (1)", "Go to Instantiation", "top.u_leaf (2)"), topShown.map { it.second.lensText() })

        // sub.sv: its Go to Instantiation lens is on `sub`; running it opens top.sv at the instantiation.
        myFixture.configureFromExistingVirtualFile(sub)
        openFileAndWaitForLspClient(sub)
        val subNameStart = subText.indexOf("sub")
        var subShown: List<Pair<TextRange, CodeVisionEntry>>? = null
        PlatformTestUtil.waitWithEventsDispatching(
            { "expected 2 lenses (Go to Instantiation + showInHierarchy) for sub.sv; shown=${subShown?.map { it.first to it.second.lensText() }}" },
            { subShown = displayedLenses(selectedEditor()); subShown.orEmpty().size >= 2 },
            30,
        )
        val sortedSub = subShown!!.sortedBy { it.first.startOffset }
        assertEquals(2, sortedSub.size)
        val hierLens = sortedSub.single { it.second.lensText() != "Go to Instantiation" }
        val subLens = sortedSub.single { it.second.lensText() == "Go to Instantiation" }
        assertEquals(TextRange(subNameStart, subNameStart + "sub".length), subLens.first)
        assertEquals(TextRange(subNameStart, subNameStart + "sub".length), hierLens.first)
        assertEquals("top.u_sub (1)", hierLens.second.lensText())

        // showInHierarchy click: the argument the real server sent, as lsp4j decoded it, reaches the dispatch point.
        val dispatched = CopyOnWriteArrayList<Pair<Project, String>>()
        RtlumeShowInHierarchyDispatch.handler = { p, path -> dispatched.add(p to path) }
        try {
            (hierLens.second as ClickableTextCodeVisionEntry).onClick(selectedEditor())
            PlatformTestUtil.waitWithEventsDispatching(
                { "showInHierarchy click never reached the dispatch point; dispatched=$dispatched" },
                { dispatched.isNotEmpty() },
                20,
            )
            assertEquals(listOf(project to "top.u_sub"), dispatched.toList())
        } finally {
            RtlumeShowInHierarchyDispatch.resetForTest()
        }

        // Click it. The server sends window/showDocument for the instantiation line in top.sv. top.sv is closed first,
        // so the transcoder has no didOpen text for it and must convert the selection from the file on disk.
        FileEditorManager.getInstance(project).closeFile(top)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertFalse(FileEditorManager.getInstance(project).isFileOpen(top))
        (subLens.second as ClickableTextCodeVisionEntry).onClick(selectedEditor())
        val instStart = topText.indexOf("u_sub")
        PlatformTestUtil.waitWithEventsDispatching(
            {
                val e = FileEditorManager.getInstance(project).selectedTextEditor
                "Go to Instantiation did not open top.sv at u_sub: file=${e?.virtualFile?.name} sel=${e?.selectionModel?.selectionStart}-${e?.selectionModel?.selectionEnd}"
            },
            {
                val e = FileEditorManager.getInstance(project).selectedTextEditor
                e != null && e.virtualFile == top && e.selectionModel.selectionStart == instStart
            },
            20,
        )
    }

    private val genText = "/* 中文 */ module top;\n" +
        "  /* 中文 */ gen_mod u_gen();\n" +
        "endmodule\n" +
        "module gen_mod;\n" +
        "  /* 中文 */ for (genvar i = 0; i < 3; i++) begin : g\n" +
        "    /* 中文 */ leaf_g u_sg ();\n" +
        "  end\n" +
        "endmodule\n" +
        "module leaf_g;\n" +
        "endmodule\n"

    private val gson = GsonBuilder().create()

    private fun executeCommand(command: String, vararg args: Any?): Any? {
        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        return client.sendRequestSync(15_000) { languageServer ->
            languageServer.workspaceService.executeCommand(ExecuteCommandParams(command, args.toList()))
        }
    }

    private fun rawQuickPicks(file: VirtualFile): List<CodeLens> = rawLenses(file).filter { it.command?.command == "slang.quickPick" }

    /** Every raw quickPick lens as `line:character 'title'`, for failure messages. */
    private fun describeQuickPicks(file: VirtualFile): String =
        rawQuickPicks(file).joinToString { "${it.range.start.line}:${it.range.start.character} '${it.command?.title}'" }

    /** The title of the one raw quickPick lens starting at line:startChar; null when none; fails when several share the position. */
    private fun rawQuickPickTitle(file: VirtualFile, line: Int, startChar: Int): String? {
        val atPosition = rawQuickPicks(file).filter { it.range.start.line == line && it.range.start.character == startChar }
        if (atPosition.size > 1) fail("expected at most one quickPick lens at $line:$startChar, got ${describeQuickPicks(file)}")
        return atPosition.singleOrNull()?.command?.title
    }

    /** The server's active instance path for [moduleName]; a clear failure when the answer has no `instPath`. */
    private fun activeInstPath(moduleName: String): String {
        val raw = executeCommand("slang.getActiveInstance", moduleName)
        val path = (gson.toJsonTree(raw) as? JsonObject)?.get("instPath")?.takeIf { it.isJsonPrimitive }?.asString
        return path ?: throw AssertionError("slang.getActiveInstance($moduleName) returned no instPath; raw response=$raw")
    }

    /** Clears the registered interceptors; the exception's message when one was never consumed (no popup shown), else null. */
    private fun clearReportingUnconsumed(): String? = try {
        UiInterceptors.clear()
        null
    } catch (e: IllegalStateException) {
        e.message ?: e.toString()
    }

    /**
     * Clicks [entry] with [interceptor] registered. onClick reaches codeLensClicked synchronously, so an interceptor
     * still unconsumed when it returns means the popup was not shown: fail at once instead of waiting. The cleanup
     * also runs when the click threw and must not replace that exception.
     */
    private fun clickQuickPick(entry: CodeVisionEntry, interceptor: UiInterceptors.UiInterceptor<*>) {
        UiInterceptors.register(interceptor)
        val unconsumed: String?
        try {
            (entry as ClickableTextCodeVisionEntry).onClick(selectedEditor())
        } finally {
            unconsumed = clearReportingUnconsumed()
        }
        if (unconsumed != null) fail("the quickPick popup was not shown after the click ($unconsumed)")
    }

    fun testQuickPickChoiceActivatesTheChosenInstance() {
        val (top, _) = setUpDesign()
        myFixture.configureFromExistingVirtualFile(top)
        openFileAndWaitForLspClient(top)

        val leafDeclStart = topText.indexOf("leaf(input")
        val leafRange = TextRange(leafDeclStart, leafDeclStart + "leaf".length)
        val leafLine = topText.substring(0, leafDeclStart).count { it == '\n' }
        val leafChar = leafDeclStart - (topText.lastIndexOf('\n', leafDeclStart) + 1)

        var shown: List<Pair<TextRange, CodeVisionEntry>>? = null
        PlatformTestUtil.waitWithEventsDispatching(
            { "quickPick lens 'top.u_leaf (2)' never displayed; shown=${shown?.map { it.first to it.second.lensText() }}" },
            {
                shown = displayedLenses(selectedEditor())
                shown.orEmpty().any { it.second.lensText() == "top.u_leaf (2)" }
            },
            30,
        )
        val entry = shown!!.single { it.second.lensText() == "top.u_leaf (2)" }
        assertEquals(leafRange, entry.first)

        // Control: before the click the server's default instance is top.u_leaf.
        assertEquals(
            "raw quickPick lenses: ${describeQuickPicks(top)}",
            "top.u_leaf (2)",
            rawQuickPickTitle(top, leafLine, leafChar),
        )
        assertEquals("top.u_leaf", activeInstPath("leaf"))

        clickQuickPick(entry.second, ChooserInterceptor(listOf("top.u_leaf", "top.u_leaf2"), "top\\.u_leaf2"))
        PlatformTestUtil.waitWithEventsDispatching(
            { "raw quickPick title at $leafLine:$leafChar never became 'top.u_leaf2 (2)'; raw quickPick lenses: ${describeQuickPicks(top)}" },
            { rawQuickPickTitle(top, leafLine, leafChar) == "top.u_leaf2 (2)" },
            30,
        )
        assertEquals("top.u_leaf2", activeInstPath("leaf"))
    }

    /**
     * F9 (PLAN.md M17 D3): after the server's workspace/codeLens/refresh the editor must show the new title, not the
     * platform cache's old one. The raw check first tells "the server did not switch" apart from "the display is stale".
     */
    fun testDisplayedQuickPickTitleFollowsTheChosenInstance() {
        val (top, _) = setUpDesign()
        myFixture.configureFromExistingVirtualFile(top)
        openFileAndWaitForLspClient(top)

        val leafDeclStart = topText.indexOf("leaf(input")
        val leafRange = TextRange(leafDeclStart, leafDeclStart + "leaf".length)
        val leafLine = topText.substring(0, leafDeclStart).count { it == '\n' }
        val leafChar = leafDeclStart - (topText.lastIndexOf('\n', leafDeclStart) + 1)

        fun describeShown(): String =
            displayedLenses(selectedEditor())?.joinToString { "${it.first}='${it.second.lensText()}'" } ?: "<not ready>"

        var shown: List<Pair<TextRange, CodeVisionEntry>>? = null
        PlatformTestUtil.waitWithEventsDispatching(
            { "quickPick lens 'top.u_leaf (2)' never displayed; shown=${shown?.map { it.first to it.second.lensText() }}" },
            {
                shown = displayedLenses(selectedEditor())
                shown.orEmpty().any { it.second.lensText() == "top.u_leaf (2)" }
            },
            30,
        )
        val entry = shown!!.single { it.second.lensText() == "top.u_leaf (2)" }

        clickQuickPick(entry.second, ChooserInterceptor(listOf("top.u_leaf", "top.u_leaf2"), "top\\.u_leaf2"))
        PlatformTestUtil.waitWithEventsDispatching(
            { "server did not switch: raw title at $leafLine:$leafChar never became 'top.u_leaf2 (2)'; raw=${describeQuickPicks(top)}" },
            { rawQuickPickTitle(top, leafLine, leafChar) == "top.u_leaf2 (2)" },
            30,
        )
        PlatformTestUtil.waitWithEventsDispatching(
            { "server switched but the display is stale (F9); displayed=${describeShown()}" },
            {
                val now = displayedLenses(selectedEditor()).orEmpty()
                now.any { it.first == leafRange && it.second.lensText() == "top.u_leaf2 (2)" } &&
                    now.none { it.second.lensText() == "top.u_leaf (2)" }
            },
            30,
        )
    }

    /**
     * M17 C2: choosing an instance in the editor's quickPick makes the server send slang/activeInstanceChanged, and an
     * existing hierarchy panel selects it. Without the handler on [RtlumeLsp4jClient] the selection never moves.
     */
    fun testQuickPickChoiceSelectsTheInstanceInTheHierarchyPanel() {
        val (top, _) = setUpDesign()
        val buildFile = myFixture.findFileInTempDir("d.f")
        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.BUILD_FILE
        RtlumeProjectSettings.getInstance(project).buildFile = buildFile.path
        myFixture.configureFromExistingVirtualFile(top)
        openFileAndWaitForLspClient(top)

        val panel = RtlumeHierarchyPanel(project)
        Disposer.register(testRootDisposable, panel)
        try {
            fun selected(): String? = panel.currentTree()?.selectionPath
                ?.let { (TreeUtil.getAbstractTreeNode(it) as? RtlumeHierItemTreeNode)?.hierPath }
            PlatformTestUtil.waitWithEventsDispatching(
                { "hierarchy tree never showed the design; card=${panel.currentCardForTest()}" },
                { panel.currentTree()?.let { t -> t.rowCount > 0 && TreeUtil.getAbstractTreeNode(t.getPathForRow(0)) is RtlumeHierItemTreeNode } == true },
                30,
            )
            assertNull("nothing selected before the click", selected())

            var shown: List<Pair<TextRange, CodeVisionEntry>>? = null
            PlatformTestUtil.waitWithEventsDispatching(
                { "quickPick lens 'top.u_leaf (2)' never displayed; shown=${shown?.map { it.first to it.second.lensText() }}" },
                {
                    shown = displayedLenses(selectedEditor())
                    shown.orEmpty().any { it.second.lensText() == "top.u_leaf (2)" }
                },
                30,
            )
            val entry = shown!!.single { it.second.lensText() == "top.u_leaf (2)" }
            clickQuickPick(entry.second, ChooserInterceptor(listOf("top.u_leaf", "top.u_leaf2"), "top\\.u_leaf2"))

            PlatformTestUtil.waitWithEventsDispatching(
                { "panel never followed activeInstanceChanged; selected=${selected()}" },
                { selected() == "top.u_leaf2" },
                30,
            )
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testGenerateForQuickPickActivatesTheChosenIteration() {
        myFixture.addFileToProject(".slang/server.json", "{\"build\":\"d.f\"}\n")
        myFixture.addFileToProject("d.f", "gen.sv\n")
        val gen = myFixture.addFileToProject("gen.sv", genText).virtualFile
        myFixture.configureFromExistingVirtualFile(gen)
        openFileAndWaitForLspClient(gen)

        val forStart = genText.indexOf("for (genvar")
        val forRange = TextRange(forStart, forStart + "for".length)
        val forLine = genText.substring(0, forStart).count { it == '\n' }
        val forChar = forStart - (genText.lastIndexOf('\n', forStart) + 1)

        var shown: List<Pair<TextRange, CodeVisionEntry>>? = null
        PlatformTestUtil.waitWithEventsDispatching(
            { "quickPick lens on the for token never displayed; shown=${shown?.map { it.first to it.second.lensText() }}" },
            {
                shown = displayedLenses(selectedEditor())
                shown.orEmpty().any { it.first == forRange }
            },
            30,
        )
        val entry = shown!!.single { it.first == forRange }
        assertEquals("top.u_gen.g[0]", entry.second.lensText())
        // Two quickPick lenses in gen.sv: the `for` token and the leaf_g name; the position filter must tell them apart.
        assertEquals("raw quickPick lenses: ${describeQuickPicks(gen)}", 2, rawQuickPicks(gen).size)
        assertEquals(
            "raw quickPick lenses: ${describeQuickPicks(gen)}",
            "top.u_gen.g[0]",
            rawQuickPickTitle(gen, forLine, forChar),
        )
        assertTrue(
            "expected a 'top.u_gen.g[0].u_sg (3)' lens on leaf_g, got ${describeQuickPicks(gen)}",
            rawQuickPicks(gen).any { it.command?.title == "top.u_gen.g[0].u_sg (3)" },
        )

        clickQuickPick(
            entry.second,
            ChooserInterceptor(listOf("top.u_gen.g[0]", "top.u_gen.g[1]", "top.u_gen.g[2]"), "top\\.u_gen\\.g\\[1\\]"),
        )
        PlatformTestUtil.waitWithEventsDispatching(
            { "raw for-token quickPick title at $forLine:$forChar never became 'top.u_gen.g[1]'; raw quickPick lenses: ${describeQuickPicks(gen)}" },
            { rawQuickPickTitle(gen, forLine, forChar) == "top.u_gen.g[1]" },
            30,
        )
    }
}
