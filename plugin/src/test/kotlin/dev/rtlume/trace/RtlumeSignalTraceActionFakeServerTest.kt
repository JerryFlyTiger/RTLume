package dev.rtlume.trace

import com.google.gson.JsonObject
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.impl.ProgressManagerImpl
import com.intellij.openapi.progress.util.ProgressWindow
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.PlatformTestUtil
import dev.rtlume.lsp.RtlumeFakeServerLspTestCase
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * PLAN.md M15b-2b: the wiring of [RtlumeSignalTraceAction] (direction, caret offset, client, navigation, hint outcome,
 * progress title) against the fake server.
 *
 * Probe result: under the unit-test application `ProgressManager.run(Task.Backgroundable)` is synchronous for the
 * caller: `run` executes on a pooled thread while the EDT pumps events under a `ProgressWindow`, then `onSuccess` runs
 * on the EDT before `actionPerformed` returns. The command, caret and title tests rely on that (they assert right after
 * `perform`); an asynchronous platform would make them fail, not pass vacuously.
 */
class RtlumeSignalTraceActionFakeServerTest : RtlumeFakeServerLspTestCase() {

    private val topText = "module top;\n  logic w;\nendmodule\n"
    private val otherText = "module other;\n  logic x;\nendmodule\n"

    private lateinit var top: VirtualFile
    private lateinit var other: VirtualFile

    private fun wOffset() = topText.indexOf("logic w;") + "logic ".length

    /** Server up, [top] open with a Running client, [other] a second real file. */
    private fun startServer(responses: () -> Map<String, Any?>) {
        installFakeServer()
        top = myFixture.addFileToProject("top.sv", topText).virtualFile
        other = myFixture.addFileToProject("other.sv", otherText).virtualFile
        myFixture.configureFromExistingVirtualFile(top)
        openFileAndWaitForLspClient(top)
        fakeServer.executeCommandResponses = responses()
    }

    private fun locJson(file: VirtualFile, line: Int, character: Int): Map<String, Any> {
        val uri = RtlumeSignalTrace.runningClient(project)!!.descriptor.getFileUri(file)
        return mapOf(
            "path" to "top.w",
            "location" to mapOf(
                "uri" to uri,
                "range" to mapOf(
                    "start" to mapOf("line" to line, "character" to character),
                    "end" to mapOf("line" to line, "character" to character + 1),
                ),
            ),
        )
    }

    private fun event(): AnActionEvent {
        val ctx = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(CommonDataKeys.EDITOR, myFixture.editor)
            .add(CommonDataKeys.VIRTUAL_FILE, top)
            .build()
        return AnActionEvent.createEvent(ctx, Presentation(), "test", ActionUiKind.NONE, null)
    }

    private fun perform(action: RtlumeSignalTraceAction) = action.actionPerformed(event())

    private fun newTask(direction: RtlumeSignalTraceDirection, offset: Int = wOffset(), editor: Editor = myFixture.editor) =
        RtlumeSignalTraceAction.TraceTask(project, editor, top, offset, direction, RtlumeSignalTraceAction.titleFor(direction))

    /** Runs the task's background part on a pooled thread, then `onSuccess` on the EDT. */
    private fun runTask(task: RtlumeSignalTraceAction.TraceTask) {
        ApplicationManager.getApplication().executeOnPooledThread { task.run(EmptyProgressIndicator()) }.get(40, TimeUnit.SECONDS)
        task.onSuccess()
    }

    private fun coneCommands() = fakeServer.executeCommandRequests.map { it.command }.filter { it != "slang.getInstances" }

    private fun instancePosition(index: Int = 0): Pair<Int, Int> {
        val req = fakeServer.executeCommandRequests.filter { it.command == "slang.getInstances" }[index]
        val pos = (req.arguments[0] as JsonObject).getAsJsonObject("position")
        return pos["line"].asInt to pos["character"].asInt
    }

    fun testLoadsActionSendsLoadsCommand() {
        startServer { mapOf("slang.getInstances" to listOf("top.w")) }
        myFixture.editor.caretModel.moveToOffset(wOffset())
        perform(RtlumeShowSignalLoadsAction())
        assertEquals(listOf("slang.getLoadsWithLocation"), coneCommands())
    }

    fun testDriversActionSendsDriversCommand() {
        startServer { mapOf("slang.getInstances" to listOf("top.w")) }
        myFixture.editor.caretModel.moveToOffset(wOffset())
        perform(RtlumeShowSignalDriversAction())
        assertEquals(listOf("slang.getDriversWithLocation"), coneCommands())
    }

    fun testActionSendsCaretPositionToServer() {
        startServer { mapOf("slang.getInstances" to listOf("top.w")) }
        myFixture.editor.caretModel.moveToOffset(wOffset())
        perform(RtlumeShowSignalDriversAction())
        assertEquals(1 to 8, instancePosition(0))

        // The caret is read when the action runs: a different caret gives a different request.
        myFixture.editor.caretModel.moveToOffset(0)
        perform(RtlumeShowSignalDriversAction())
        assertEquals(0 to 0, instancePosition(1))
    }

    fun testActionProgressTitleFollowsDirection() {
        startServer { mapOf("slang.getInstances" to listOf("top.w")) }
        myFixture.editor.caretModel.moveToOffset(wOffset())
        fakeServer.executeCommandDelaysMillis = mapOf("slang.getInstances" to 1500L)
        for ((action, title) in listOf(
            RtlumeShowSignalDriversAction() to "Finding signal drivers",
            RtlumeShowSignalLoadsAction() to "Finding signal loads",
        )) {
            val titles = CopyOnWriteArrayList<String>()
            val poller = ApplicationManager.getApplication().executeOnPooledThread {
                val end = System.currentTimeMillis() + 10_000
                while (System.currentTimeMillis() < end && titles.isEmpty()) {
                    ProgressManagerImpl.getCurrentIndicators().filterIsInstance<ProgressWindow>().forEach { titles.add(it.title) }
                    Thread.sleep(20)
                }
            }
            perform(action)
            poller.get(15, TimeUnit.SECONDS)
            assertEquals(listOf(title), titles.distinct())
        }
    }

    fun testSingleResultNavigatesToTargetFile() {
        startServer {
            mapOf(
                "slang.getInstances" to listOf("top.w"),
                "slang.getLoadsWithLocation" to listOf(locJson(other, 1, 8)),
            )
        }
        myFixture.editor.caretModel.moveToOffset(wOffset())
        assertEquals(top, FileEditorManager.getInstance(project).selectedEditor?.file)

        perform(RtlumeShowSignalLoadsAction())
        val fem = FileEditorManager.getInstance(project)
        PlatformTestUtil.waitWithEventsDispatching(
            "expected the editor to jump to other.sv",
            { fem.selectedTextEditor?.virtualFile == other },
            30,
        )
        val editor = fem.selectedTextEditor!!
        val expected = editor.document.getLineStartOffset(1) + 8
        assertEquals(expected, editor.caretModel.offset)
    }

    fun testRunningServerSetsClientAndOutcome() {
        startServer {
            mapOf(
                "slang.getInstances" to listOf("top.w"),
                "slang.getDriversWithLocation" to listOf(locJson(other, 1, 8)),
            )
        }
        val task = newTask(RtlumeSignalTraceDirection.DRIVERS)
        runTask(task)
        assertNotNull(task.client)
        assertSame(RtlumeSignalTrace.runningClient(project), task.client)
        val outcome = task.outcome as RtlumeSignalTraceOutcome.Navigate
        assertEquals("Drivers of top.w", outcome.title)
        assertEquals(1, outcome.locations.size)
    }

    fun testNoSignalOutcomeIsHint() {
        startServer { emptyMap() }
        val task = newTask(RtlumeSignalTraceDirection.DRIVERS)
        runTask(task)
        val outcome = task.outcome as RtlumeSignalTraceOutcome.Hint
        assertTrue(outcome.text, outcome.text.startsWith("No signal from the design"))
        assertNotNull(task.client)
    }

    fun testEmptyConeOutcomeIsHint() {
        startServer { mapOf("slang.getInstances" to listOf("top.w"), "slang.getLoadsWithLocation" to emptyList<Any>()) }
        val task = newTask(RtlumeSignalTraceDirection.LOADS)
        runTask(task)
        assertEquals(RtlumeSignalTraceOutcome.Hint("No loads found for top.w."), task.outcome)
    }

    fun testNoServerOutcomeIsHint() {
        // A standalone editor, not the fixture's: opening the file through FileEditorManager would let tearDown's
        // event dispatch start a real slang-server for it (no fake server is installed here).
        top = myFixture.addFileToProject("top.sv", topText).virtualFile
        val editor = EditorFactory.getInstance().createEditor(FileDocumentManager.getInstance().getDocument(top)!!, project)
        try {
            assertNull("precondition: no running client", RtlumeSignalTrace.runningClient(project))
            val task = newTask(RtlumeSignalTraceDirection.DRIVERS, editor = editor)
            runTask(task)
            assertNull(task.client)
            assertEquals(RtlumeSignalTraceOutcome.Hint("slang-server is not running."), task.outcome)
        } finally {
            EditorFactory.getInstance().releaseEditor(editor)
        }
    }
}
