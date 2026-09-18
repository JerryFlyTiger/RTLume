package dev.rtlume.lsp

import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.PlatformTestUtil
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

/**
 * PLAN.md §4 M2 未解決事項 4: [RtlumeLspClientDescriptor]'s diagnostics
 * customizer must drop the server's two confirmed cross-file false-positive
 * shapes exactly when [RtlumeUnitScopeIndex] proves another project file
 * really declares the name, and must never drop anything else (a real typo,
 * or the same shape when nothing declares the name anywhere).
 *
 * Uses the same [RtlumeFakeLspServer] seam as [RtlumeFakeServerFeatureTest].
 */
class RtlumeFalsePositiveDiagnosticsFakeServerTest : RtlumeFakeServerLspTestCase() {

    // fakeServer lifecycle and installFakeServer() are inherited from
    // RtlumeFakeServerLspTestCase - see that class's KDoc for why tearDown
    // must stop clients before stopping the fake server.

    private fun fileUri(file: VirtualFile): String = RtlumeLspClientDescriptor(project, "unused").getFileUri(file)

    private fun unknownMacroDiagnostic(name: String) =
        Diagnostic(Range(Position(0, 0), Position(0, 5)), "unknown macro or compiler directive '`$name'", DiagnosticSeverity.Error, "slang")

    private fun undeclaredIdentifierDiagnostic(name: String) =
        Diagnostic(Range(Position(0, 0), Position(0, 5)), "use of undeclared identifier '$name'", DiagnosticSeverity.Error, "slang")

    private fun waitForIndexing() {
        PlatformTestUtil.waitWithEventsDispatching(
            "dumb mode never finished indexing the fixture files",
            { !DumbService.isDumb(project) },
            20,
        )
    }

    /** Opens [file] through the real editor path (starts the fake-server LSP client, triggers didOpen) then asserts on the resulting highlighting. */
    private fun assertMessageEventuallyHighlighted(file: VirtualFile, message: String, shouldBeHighlighted: Boolean) {
        myFixture.configureFromExistingVirtualFile(file)
        openFileAndWaitForLspClient(file)
        fun hasIt() = myFixture.doHighlighting().any { it.description == message && it.severity == HighlightSeverity.ERROR }

        if (shouldBeHighlighted) {
            PlatformTestUtil.waitWithEventsDispatching(
                "expected '$message' to show up as a highlight for ${file.name}",
                { hasIt() },
                10,
            )
        } else {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(500)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        }
        assertEquals(shouldBeHighlighted, hasIt())
    }

    fun testUnknownMacroDefinedInAnotherFileIsSuppressed() {
        myFixture.addFileToProject("defs.sv", "`define WIDTH 8\n")
        val mainFile = myFixture.addFileToProject("main.sv", "module top(input logic [`WIDTH-1:0] a);\nendmodule\n")
        waitForIndexing()

        fakeServer.diagnosticsByUri = mapOf(fileUri(mainFile.virtualFile) to listOf(unknownMacroDiagnostic("WIDTH")))
        installFakeServer()

        assertMessageEventuallyHighlighted(mainFile.virtualFile, "unknown macro or compiler directive '`WIDTH'", shouldBeHighlighted = false)
    }

    fun testUnknownMacroDefinedNowhereStillShows() {
        val mainFile = myFixture.addFileToProject("main2.sv", "module top(input logic [`GHOST-1:0] a);\nendmodule\n")
        waitForIndexing()

        fakeServer.diagnosticsByUri = mapOf(fileUri(mainFile.virtualFile) to listOf(unknownMacroDiagnostic("GHOST")))
        installFakeServer()

        assertMessageEventuallyHighlighted(mainFile.virtualFile, "unknown macro or compiler directive '`GHOST'", shouldBeHighlighted = true)
    }

    fun testUndeclaredIdentifierWithUnitScopeTypedefElsewhereIsSuppressed() {
        myFixture.addFileToProject("types.sv", "typedef logic [7:0] byte_t;\n")
        val mainFile = myFixture.addFileToProject("main3.sv", "module top(input byte_t a);\nendmodule\n")
        waitForIndexing()

        fakeServer.diagnosticsByUri = mapOf(fileUri(mainFile.virtualFile) to listOf(undeclaredIdentifierDiagnostic("byte_t")))
        installFakeServer()

        assertMessageEventuallyHighlighted(mainFile.virtualFile, "use of undeclared identifier 'byte_t'", shouldBeHighlighted = false)
    }

    fun testUndeclaredIdentifierDefinedNowhereStillShows() {
        val mainFile = myFixture.addFileToProject("main4.sv", "module top(input undeclared_sig a);\nendmodule\n")
        waitForIndexing()

        fakeServer.diagnosticsByUri = mapOf(fileUri(mainFile.virtualFile) to listOf(undeclaredIdentifierDiagnostic("undeclared_sig")))
        installFakeServer()

        assertMessageEventuallyHighlighted(mainFile.virtualFile, "use of undeclared identifier 'undeclared_sig'", shouldBeHighlighted = true)
    }

    /** A typedef declared INSIDE another file's module is not $unit scope, so it must not suppress. */
    fun testTypedefDeclaredInsideAnotherModuleDoesNotSuppress() {
        myFixture.addFileToProject("types2.sv", "module holder;\n  typedef logic [7:0] byte_t;\nendmodule\n")
        val mainFile = myFixture.addFileToProject("main5.sv", "module top(input byte_t a);\nendmodule\n")
        waitForIndexing()

        fakeServer.diagnosticsByUri = mapOf(fileUri(mainFile.virtualFile) to listOf(undeclaredIdentifierDiagnostic("byte_t")))
        installFakeServer()

        assertMessageEventuallyHighlighted(mainFile.virtualFile, "use of undeclared identifier 'byte_t'", shouldBeHighlighted = true)
    }

    fun testUnrelatedErrorMessageStillShows() {
        val mainFile = myFixture.addFileToProject("main6.sv", "module top;\nendmodule\n")
        waitForIndexing()

        val unrelated = Diagnostic(Range(Position(0, 0), Position(0, 5)), "expected ';'", DiagnosticSeverity.Error, "slang")
        fakeServer.diagnosticsByUri = mapOf(fileUri(mainFile.virtualFile) to listOf(unrelated))
        installFakeServer()

        assertMessageEventuallyHighlighted(mainFile.virtualFile, "expected ';'", shouldBeHighlighted = true)
    }

    /** The name must be declared in ANOTHER file - a definition only in the same file does not suppress. */
    fun testMacroDefinedOnlyInTheSameFileDoesNotSuppress() {
        val mainFile = myFixture.addFileToProject("main7.sv", "`define WIDTH 8\nmodule top(input logic [`WIDTH-1:0] a);\nendmodule\n")
        waitForIndexing()

        fakeServer.diagnosticsByUri = mapOf(fileUri(mainFile.virtualFile) to listOf(unknownMacroDiagnostic("WIDTH")))
        installFakeServer()

        assertMessageEventuallyHighlighted(mainFile.virtualFile, "unknown macro or compiler directive '`WIDTH'", shouldBeHighlighted = true)
    }

    // NOTE: a test for `isSuppressedCrossFileFalsePositive`'s
    // `DumbService.isDumb` branch was attempted here and removed - see the
    // implementer's report to the caller of this task for why: myFixture's
    // `doHighlighting()` unconditionally instantiates a fresh
    // `TestDaemonCodeAnalyzerImpl` per call that insists on smart mode
    // before running, with no exposed way to override that from test code,
    // so forcing dumb mode around `assertMessageEventuallyHighlighted`
    // (tried both `DumbServiceImpl.isDumb = true` and
    // `DumbModeTestUtils.startEternalDumbModeTask`) deadlocks instead of
    // exercising the branch.

    /**
     * `UNDECLARED_IDENTIFIER_MESSAGE` is matched with `matchEntire`, not
     * `find` (see its KDoc in RtlumeLspClientDescriptor.kt): every other
     * test's diagnostic message happens to equal the regex's whole match, so
     * swapping in `find` wouldn't turn any of them red. This one must never
     * be suppressed even though a symbol with that name is genuinely
     * declared elsewhere.
     *
     * The extra text is deliberately only a *prefix*. The regex's `'(.+)'`
     * is greedy, so trailing text containing another apostrophe would make
     * `find` capture garbage (`byte_t' (did you mean 'byte_u`), which is
     * absent from the index and would not be suppressed either - leaving the
     * test green under the `find` mutation. With a prefix alone, `find`
     * captures a clean `byte_t`, which *is* in the index, so the mutation
     * suppresses the highlight and this test turns red.
     */
    fun testMessageThatOnlyContainsTheShapeIsNotSuppressed() {
        myFixture.addFileToProject("types3.sv", "typedef logic [7:0] byte_t;\n")
        val mainFile = myFixture.addFileToProject("main9.sv", "module top(input byte_t a);\nendmodule\n")
        waitForIndexing()

        val message = "note: use of undeclared identifier 'byte_t'"
        val notQuiteShaped = Diagnostic(Range(Position(0, 0), Position(0, 5)), message, DiagnosticSeverity.Error, "slang")
        fakeServer.diagnosticsByUri = mapOf(fileUri(mainFile.virtualFile) to listOf(notQuiteShaped))
        installFakeServer()

        assertMessageEventuallyHighlighted(mainFile.virtualFile, message, shouldBeHighlighted = true)
    }
}
