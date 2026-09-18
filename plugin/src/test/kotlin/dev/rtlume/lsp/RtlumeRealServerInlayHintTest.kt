package dev.rtlume.lsp

import com.intellij.codeInsight.hints.presentation.PresentationRenderer
import com.intellij.openapi.editor.Inlay
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.util.getLsp4jRange
import com.intellij.testFramework.PlatformTestUtil
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.TextDocumentIdentifier

/**
 * PLAN.md §4 M2 未解決事項 2: proves inlay hints actually render against real
 * slang-server v0.3.0 with no build file at all - the previous M2 attempts
 * (`.slang/server.json` config, `setBuildFile`+`setTopLevel`) were probing
 * the wrong thing; the real root cause (a whole-document range whose end is
 * past EOF gets rejected by slang-server, see `dev/probes/slang_inlay_hint_probe.py`)
 * does not apply to the range IntelliJ's platform itself sends, so no
 * production code change was needed here.
 */
class RtlumeRealServerInlayHintTest : RtlumeHeavyLspTestCase() {

    fun testOrderedInstancePortsAndFunctionArgsShowInlayHints() {
        val text = """
            module adder(input logic clk, input logic [7:0] a, output logic [8:0] sum);
            endmodule

            module top;
              logic w_clk;
              logic [7:0] w_a;
              logic [8:0] w_sum;
              adder u(w_clk, w_a, w_sum);
              function int add(int x, int y);
                return x + y;
              endfunction
              initial begin
                int r = add(5, 10);
              end
            endmodule
        """.trimIndent() + "\n"
        val psiFile = myFixture.addFileToProject("adder.sv", text)
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        // Offsets of the instantiation's actual (signal) tokens - the last
        // occurrence of each, since the same names also appear at their
        // declarations above.
        val clkOffset = text.lastIndexOf("w_clk")
        val aOffset = text.lastIndexOf("w_a")
        val sumOffset = text.lastIndexOf("w_sum")
        val fiveOffset = text.indexOf("5, 10")
        val tenOffset = text.indexOf("10)")

        PlatformTestUtil.waitWithEventsDispatching(
            "expected RTLume inlay hints to appear for ${psiFile.name}",
            {
                myFixture.doHighlighting()
                inlineInlays(psiFile.virtualFile).size >= 5
            },
            30,
        )

        val inlays = inlineInlays(psiFile.virtualFile).associate { it.offset to renderedText(it) }
        assertEquals("clk:", inlays[clkOffset])
        assertEquals("a:", inlays[aOffset])
        assertEquals("sum:", inlays[sumOffset])
        assertEquals("x:", inlays[fiveOffset])
        assertEquals("y:", inlays[tenOffset])
    }

    /**
     * Negative control: a file with no instantiations or multi-arg calls
     * gets zero RTLume inlays. "The server has answered" is made observable
     * by sending `textDocument/inlayHint` directly through the client (same
     * request the platform's own inlay hints cache sends) rather than
     * sleeping, per PLAN.md §4 M2 spec 7's no-sleep-on-EDT rule.
     */
    fun testFileWithNoInstantiationsOrCallsHasNoInlayHints() {
        val text = "module lonely(input logic a, output logic y);\n  assign y = a;\nendmodule\n"
        val psiFile = myFixture.addFileToProject("lonely.sv", text)
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        val client = LspClientManager.getInstance(project).getClients(RtlumeLspIntegrationProvider::class.java).first()
        val document = myFixture.editor.document
        val range = getLsp4jRange(document, 0, document.textLength)
        val response = client.sendRequestSync(15_000) { languageServer ->
            languageServer.textDocumentService.inlayHint(
                InlayHintParams(TextDocumentIdentifier(client.descriptor.getFileUri(psiFile.virtualFile)), range),
            )
        }
        assertNotNull("expected slang-server to actually answer textDocument/inlayHint", response)
        assertTrue("expected no inlay hints for a file with no instantiations/calls, got: $response", response!!.isEmpty())

        myFixture.doHighlighting()
        assertTrue(
            "expected no RTLume inlays to have been rendered either",
            inlineInlays(psiFile.virtualFile).isEmpty(),
        )
    }

    private fun inlineInlays(file: com.intellij.openapi.vfs.VirtualFile): List<Inlay<*>> {
        if (myFixture.file.virtualFile != file) myFixture.configureFromExistingVirtualFile(file)
        val document = myFixture.editor.document
        return myFixture.editor.inlayModel.getInlineElementsInRange(0, document.textLength)
    }

    /**
     * [PresentationRenderer.toString] delegates through the presentation tree
     * down to [com.intellij.codeInsight.hints.presentation.TextInlayPresentation.toString],
     * which returns exactly the rendered text - the same mechanism the
     * platform's own inlay hint dump tests use (`InlayDumpUtil.dumpInlays`'s
     * default `renderer = { r, _ -> r.toString() }`).
     */
    private fun renderedText(inlay: Inlay<*>): String = inlay.renderer.toString()
}
