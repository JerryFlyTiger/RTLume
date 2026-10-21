package dev.rtlume.lsp

import com.intellij.codeInsight.codeVision.CodeVisionEntry
import com.intellij.codeInsight.codeVision.CodeVisionProvider
import com.intellij.codeInsight.codeVision.CodeVisionState
import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.codeInsight.codeVision.ui.model.TextCodeVisionEntry
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.testFramework.PlatformTestUtil
import org.eclipse.lsp4j.CodeLens
import org.eclipse.lsp4j.CodeLensParams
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
}
