package dev.rtlume.trace

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.testFramework.TestActionEvent
import dev.rtlume.RtlumePlatformTestCase
import java.util.concurrent.CancellationException

class RtlumeSignalTraceActionTest : RtlumePlatformTestCase() {

    private fun inPopup(id: String): Boolean {
        val am = ActionManager.getInstance()
        val group = am.getAction("EditorPopupMenu") as DefaultActionGroup
        return group.getChildActionsOrStubs().any { am.getId(it) == id }
    }

    fun `test drivers action is registered in the editor popup`() {
        val a = ActionManager.getInstance().getAction("dev.rtlume.trace.ShowSignalDrivers")
        assertTrue("was $a", a is RtlumeShowSignalDriversAction)
        assertTrue(inPopup("dev.rtlume.trace.ShowSignalDrivers"))
    }

    fun `test loads action is registered in the editor popup`() {
        val a = ActionManager.getInstance().getAction("dev.rtlume.trace.ShowSignalLoads")
        assertTrue("was $a", a is RtlumeShowSignalLoadsAction)
        assertTrue(inPopup("dev.rtlume.trace.ShowSignalLoads"))
    }

    fun `test visible for sv and v files with editor`() {
        for (name in listOf("a.sv", "a.v")) {
            myFixture.configureByText(name, "module m; endmodule")
            val file = myFixture.file.virtualFile
            assertTrue(name, RtlumeSignalTraceAction.isAvailable(project, myFixture.editor, file))
        }
    }

    fun `test hidden for non rtlume file`() {
        myFixture.configureByText("a.txt", "module m; endmodule")
        assertFalse(RtlumeSignalTraceAction.isAvailable(project, myFixture.editor, myFixture.file.virtualFile))
    }

    fun `test hidden without editor or project or file`() {
        myFixture.configureByText("a.sv", "module m; endmodule")
        val file = myFixture.file.virtualFile
        assertFalse(RtlumeSignalTraceAction.isAvailable(project, null, file))
        assertFalse(RtlumeSignalTraceAction.isAvailable(null, myFixture.editor, file))
        assertFalse(RtlumeSignalTraceAction.isAvailable(project, myFixture.editor, null))
    }

    fun `test ProcessCanceledException is passed through as is`() {
        val pce = ProcessCanceledException()
        assertSame(pce, RtlumeSignalTraceAction.asProcessCanceled(pce))
    }

    fun `test other CancellationException is wrapped with the original as cause`() {
        val ce = CancellationException("cancelled")
        val out = RtlumeSignalTraceAction.asProcessCanceled(ce)
        assertSame(ce, out.cause)
    }

    private fun updateVisible(fileName: String, withEditor: Boolean): Boolean {
        myFixture.configureByText(fileName, "module m; endmodule")
        val action = RtlumeShowSignalDriversAction()
        val b = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(CommonDataKeys.VIRTUAL_FILE, myFixture.file.virtualFile)
        if (withEditor) b.add(CommonDataKeys.EDITOR, myFixture.editor)
        val event = TestActionEvent.createTestEvent(action, b.build())
        action.update(event)
        return event.presentation.isEnabledAndVisible
    }

    fun `test update shows for sv file`() {
        assertTrue(updateVisible("a.sv", true))
    }

    fun `test update hides for txt file`() {
        assertFalse(updateVisible("a.txt", true))
    }

    fun `test update hides without editor`() {
        assertFalse(updateVisible("a.sv", false))
    }

    fun `test update thread is BGT`() {
        assertEquals(ActionUpdateThread.BGT, RtlumeShowSignalDriversAction().actionUpdateThread)
        assertEquals(ActionUpdateThread.BGT, RtlumeShowSignalLoadsAction().actionUpdateThread)
    }

    fun `test actions are DumbAware`() {
        assertTrue(RtlumeShowSignalDriversAction().isDumbAware)
        assertTrue(RtlumeShowSignalLoadsAction().isDumbAware)
    }

    fun `test direction mapping`() {
        assertEquals(RtlumeSignalTraceDirection.DRIVERS, RtlumeShowSignalDriversAction().direction)
        assertEquals(RtlumeSignalTraceDirection.LOADS, RtlumeShowSignalLoadsAction().direction)
    }

    private fun task(direction: RtlumeSignalTraceDirection): RtlumeSignalTraceAction.TraceTask {
        myFixture.configureByText("a.sv", "module m; endmodule")
        return RtlumeSignalTraceAction.TraceTask(
            project, myFixture.editor, myFixture.file.virtualFile, 0, direction,
            RtlumeSignalTraceAction.titleFor(direction),
        )
    }

    fun `test trace task is cancellable and titled by direction`() {
        val d = task(RtlumeSignalTraceDirection.DRIVERS)
        assertTrue(d.isCancellable)
        assertEquals("Finding signal drivers", d.title)
        val l = task(RtlumeSignalTraceDirection.LOADS)
        assertTrue(l.isCancellable)
        assertEquals("Finding signal loads", l.title)
        assertNull(l.outcome)
        assertNull(l.client)
    }

    fun `test run without a server stores the not running hint`() {
        val t = task(RtlumeSignalTraceDirection.DRIVERS)
        t.run(EmptyProgressIndicator())
        assertEquals(RtlumeSignalTraceOutcome.Hint("slang-server is not running."), t.outcome)
        assertNull(t.client)
    }

    fun `test rethrowing wraps non PCE cancellation with original cause`() {
        val ce = CancellationException("x")
        try {
            RtlumeSignalTraceAction.rethrowingAsProcessCanceled<Unit> { throw ce }
            fail("expected PCE")
        } catch (e: ProcessCanceledException) {
            assertSame(ce, e.cause)
        }
    }

    fun `test rethrowing passes PCE as is`() {
        val pce = ProcessCanceledException()
        try {
            RtlumeSignalTraceAction.rethrowingAsProcessCanceled<Unit> { throw pce }
            fail("expected PCE")
        } catch (e: ProcessCanceledException) {
            assertSame(pce, e)
        }
    }

    fun `test rethrowing does not convert other exceptions`() {
        val ise = IllegalStateException("boom")
        try {
            RtlumeSignalTraceAction.rethrowingAsProcessCanceled<Unit> { throw ise }
            fail("expected ISE")
        } catch (e: IllegalStateException) {
            assertSame(ise, e)
        }
    }

    fun `test rethrowing returns block value`() {
        assertEquals(42, RtlumeSignalTraceAction.rethrowingAsProcessCanceled { 42 })
    }
}
