package dev.rtlume.project

import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.RtlumeFakeServerLspTestCase
import java.io.File

/**
 * Regression test for M3a 第 1 輪冷讀 item 1: `serverInitialized` used to call
 * [RtlumeCompilationSourceSync.onServerInitialized] directly from lsp4j's
 * single read-dispatch thread. `sendCommand`'s `client.sendRequestSync`
 * blocks that same thread waiting for a response that only *that* thread can
 * ever read - a self-deadlock resolved only by the 10s `sendRequestSync`
 * timeout, even though the fake/real server answers essentially instantly.
 *
 * Measured against the pre-fix code (dispatch inline, no pooled thread):
 * [RtlumeCompilationSourceSync.lastSendCommandDurationMillis] was
 * consistently ~10000ms. This test pins it well under that, so it fails
 * outright if the dispatch is ever moved back onto the read-dispatch thread.
 */
class RtlumeSelfDeadlockRegressionTest : RtlumeFakeServerLspTestCase() {

    fun testServerInitializedDoesNotSelfDeadlockOnSendCommand() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val buildFile = File(psiFile.virtualFile.parent.path, "design.f").apply { writeText("top.sv\n") }

        RtlumeProjectSettings.getInstance(project).compilationSource = RtlumeCompilationSource.BUILD_FILE
        RtlumeProjectSettings.getInstance(project).buildFile = buildFile.absolutePath

        installFakeServer()
        myFixture.configureFromExistingVirtualFile(psiFile.virtualFile)
        openFileAndWaitForLspClient(psiFile.virtualFile)

        PlatformTestUtil.waitWithEventsDispatching(
            "expected slang.setBuildFile to be sent once the client initialized",
            { fakeServer.executeCommandRequests.any { it.command == "slang.setBuildFile" } },
            15,
        )

        // sendCommand() itself runs asynchronously on a pooled thread now, so
        // give it a moment past the request's own arrival to finish and
        // record its duration - still a tiny fraction of the old 10s stall.
        PlatformTestUtil.waitWithEventsDispatching(
            "expected RtlumeCompilationSourceSync.sendCommand to have recorded its duration",
            { RtlumeCompilationSourceSync.lastSendCommandDurationMillis >= 0 },
            15,
        )
        assertTrue(
            "expected sendCommand to complete well under the 10s self-deadlock timeout, took " +
                "${RtlumeCompilationSourceSync.lastSendCommandDurationMillis}ms",
            RtlumeCompilationSourceSync.lastSendCommandDurationMillis < 5_000,
        )
    }
}
