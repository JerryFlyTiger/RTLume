package dev.rtlume.lsp

import com.intellij.codeInsight.navigation.actions.GotoDeclarationAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.model.psi.ImplicitReferenceProvider
import com.intellij.navigation.ChooseByNameContributor
import com.intellij.navigation.ChooseByNameContributorEx
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.util.indexing.FindSymbolParameters
import java.util.concurrent.TimeUnit

/**
 * PLAN.md M13-5b: documentLink, codeAction (Expand macro intention) and workspaceSymbol against real
 * slang-server, each driven through the platform path an IDE user hits. Each positive test puts CJK
 * characters earlier on the same line as the interesting range, where a UTF-16 <-> UTF-8 conversion
 * error shows up (workspaceSymbol excepted: the server sends no range for it).
 */
class RtlumeRealServerNavigationTest : RtlumeHeavyLspTestCase() {

    private fun selectedFiles(): List<VirtualFile> = FileEditorManager.getInstance(project).selectedFiles.toList()

    /** The platform's own provider (class is internal, so it is found through its extension point). */
    private fun linkProvider(): ImplicitReferenceProvider =
        ImplicitReferenceProvider.EP_NAME.extensionList.single { it.javaClass.simpleName == "LspDocumentLinkReferenceProvider" }

    /** The provider only answers for the PsiFile itself, with a file-absolute offset. */
    private fun documentLinkReferenceAt(offset: Int) = linkProvider().getImplicitReference(myFixture.file, offset)

    private fun documentLinkRangeAt(offset: Int): TextRange? = documentLinkReferenceAt(offset)?.rangeInElement

    fun testIncludeDocumentLinkAfterCjkNavigatesToHeader() {
        val header = myFixture.addFileToProject("defs.svh", "`define DEFS_W 8\n")
        val text = "/* 中文 */ `include \"defs.svh\"\nmodule inc_top;\nendmodule\n"
        val psiFile = myFixture.addFileToProject("inc_top.sv", text)
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val nameStart = text.indexOf("defs.svh")
        val caret = nameStart + 2
        myFixture.editor.caretModel.moveToOffset(caret)

        // The link is requested lazily/asynchronously; poll the reference until it shows up.
        var range: TextRange? = null
        PlatformTestUtil.waitWithEventsDispatching(
            { "documentLink never produced a reference at the include file name" },
            { myFixture.doHighlighting(); range = documentLinkRangeAt(caret); range != null },
            20,
        )
        val linkText = myFixture.editor.document.getText(range!!)
        assertTrue("link text was <$linkText> at $range", linkText == "defs.svh" || linkText == "\"defs.svh\"")

        myFixture.testAction(GotoDeclarationAction())
        PlatformTestUtil.waitWithEventsDispatching(
            { "GotoDeclaration on the include file name did not open defs.svh; selected=${selectedFiles().map { it.name }}" },
            { selectedFiles().contains(header.virtualFile) },
            20,
        )
    }

    fun testIncludeOfMissingFileDoesNotNavigateAnywhere() {
        myFixture.addFileToProject("ok_defs.svh", "`define OK_W 8\n")
        val text = "module miss_top;\nendmodule\n" +
            "/* 中文 */ `include \"ok_defs.svh\"\n" +
            "/* 中文 */ `include \"nope_missing.svh\"\n"
        val psiFile = myFixture.addFileToProject("miss_top.sv", text)
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val okCaret = text.indexOf("ok_defs") + 2
        val caret = text.indexOf("nope_missing") + 2
        myFixture.editor.caretModel.moveToOffset(caret)
        val before = selectedFiles()
        // Control: the valid include on the same file gets a reference, so the links did arrive. Both links come
        // from the same documentLink response, so once this one is present the missing one has had its chance.
        PlatformTestUtil.waitWithEventsDispatching(
            { "documentLink never produced a reference for the valid include ok_defs.svh" },
            { myFixture.doHighlighting(); documentLinkReferenceAt(okCaret) != null },
            20,
        )
        repeat(5) {
            myFixture.doHighlighting()
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(150)
        }
        // The server answers the missing include with an empty target; the platform either builds no reference
        // or one that resolves to nothing. Either way nothing may resolve.
        val reference = documentLinkReferenceAt(caret)
        val resolved = reference?.resolveReference().orEmpty()
        assertTrue("no symbol expected for a missing include, got $resolved", reference == null || resolved.isEmpty())
        myFixture.testAction(GotoDeclarationAction())
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(before, selectedFiles())
    }

    fun testExpandMacroIntentionAfterCjkOnSameLine() {
        val text = "`define ADD1(x) ((x) + 1)\n" +
            "module mac_top;\n" +
            "  localparam int P = 5;\n" +
            "  localparam int Q = 1; /* 中文 */ localparam int R = `ADD1(P);\n" +
            "endmodule\n"
        val psiFile = myFixture.addFileToProject("mac_top.sv", text)
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        myFixture.editor.caretModel.moveToOffset(text.indexOf("`ADD1(P)") + 2)
        var names: List<String> = emptyList()
        PlatformTestUtil.waitWithEventsDispatching(
            { "no Expand macro intention; available: $names" },
            {
                names = myFixture.availableIntentions.map { it.text }
                names.any { it.contains("Expand macro", ignoreCase = true) }
            },
            20,
        )
        val intention = myFixture.availableIntentions.first { it.text.contains("Expand macro", ignoreCase = true) }
        myFixture.launchAction(intention)
        val expected = text.replace("`ADD1(P)", "((P) + 1)")
        assertEquals(expected, myFixture.editor.document.text)
    }

    private fun contributor(ep: com.intellij.openapi.extensions.ExtensionPointName<ChooseByNameContributor>): ChooseByNameContributorEx =
        ep.extensionList.single { it.javaClass.simpleName.startsWith("LspGoTo") } as ChooseByNameContributorEx

    private fun collect(
        contributor: ChooseByNameContributorEx,
        query: String,
    ): List<NavigationItem> {
        val params = FindSymbolParameters.simple(project, true)
        val out = mutableListOf<NavigationItem>()
        // The contributor blocks on a cancellable request, which needs a progress indicator on the thread.
        // Same shape as the Go to Symbol popup: a pooled thread with a progress indicator and a read action.
        ApplicationManager.getApplication().executeOnPooledThread {
            ProgressManager.getInstance().runProcess({
                ReadAction.run<RuntimeException> {
                    contributor.processElementsWithName(query, { out.add(it); true }, params)
                }
            }, EmptyProgressIndicator())
        }.get(20, TimeUnit.SECONDS)
        return out
    }

    /**
     * The platform keeps the last workspace/symbol answer in one slot keyed by the query string, valid until the
     * PSI modification count moves, and both contributors share it. A poll repeating one query would keep reading
     * that first answer, so ask for a different query first to make the next one reach the server.
     */
    private fun collectFresh(
        ep: com.intellij.openapi.extensions.ExtensionPointName<ChooseByNameContributor>,
        query: String,
    ): List<NavigationItem> {
        collect(contributor(ep), "zz_cache_flush")
        return collect(contributor(ep), query)
    }

    fun testWorkspaceSymbolFindsModuleAndNavigatesToItsFile() {
        val text = "/* 中文 */ module ws_target_mod;\nendmodule\n"
        val other = "module ws_other_mod;\nendmodule\n"
        val psiFile = myFixture.addFileToProject("ws_target.sv", text)
        val otherFile = myFixture.addFileToProject("ws_other.sv", other)
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        var items: List<NavigationItem> = emptyList()
        var hitEp: com.intellij.openapi.extensions.ExtensionPointName<ChooseByNameContributor>? = null
        PlatformTestUtil.waitWithEventsDispatching(
            { "workspaceSymbol never returned ws_target_mod; last items=${items.map { it.name }}" },
            {
                // Remember which EP produced the hit so the later queries only ask that one.
                hitEp = listOf(ChooseByNameContributor.CLASS_EP_NAME, ChooseByNameContributor.SYMBOL_EP_NAME).firstOrNull { ep ->
                    items = collectFresh(ep, "ws_target_mod")
                    items.any { it.name == "ws_target_mod" }
                }
                hitEp != null
            },
            30,
        )
        val ep = hitEp!!
        val hit = items.first { it.name == "ws_target_mod" }
        // Positive control for the decoy: a broader query finds both modules, so ws_other_mod is indexed.
        // Polled, since the target being indexed does not prove the other file already is.
        var broad: List<String> = emptyList()
        PlatformTestUtil.waitWithEventsDispatching(
            { "ws_ query should find both modules, got $broad" },
            {
                broad = collectFresh(ep, "ws_").mapNotNull { it.name }
                "ws_target_mod" in broad && "ws_other_mod" in broad
            },
            30,
        )
        val exact = collect(contributor(ep), "ws_target_mod").mapNotNull { it.name }
        assertTrue("exact query lost its hit, got $exact", "ws_target_mod" in exact)
        assertFalse("decoy must not match, got $exact", "ws_other_mod" in exact)
        // The platform only opens the file for a range-less location, so make another file the selected one first.
        FileEditorManager.getInstance(project).openFile(otherFile.virtualFile, true)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(otherFile.virtualFile, selectedFiles().lastOrNull())
        assertTrue("workspace symbol item should be navigable", hit.canNavigate())
        hit.navigate(true)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(psiFile.virtualFile, selectedFiles().lastOrNull())
        // slang-server v0.3.0 answers with a URI-only WorkspaceSymbolLocation (no range), so the platform
        // opens the file at its start; there is no response position to check for this request.
    }
}
