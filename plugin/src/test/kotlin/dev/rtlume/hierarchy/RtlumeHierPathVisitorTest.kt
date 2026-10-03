package dev.rtlume.hierarchy

import com.intellij.ui.tree.TreeVisitor.Action
import junit.framework.TestCase

/**
 * M10-2b F5: the restore walk's per-node decision ([RtlumeHierarchyPanel.hierPathAction])
 * - the fake-server tests only ever see nodes all named "top", i.e. only the `.` branch.
 */
class RtlumeHierPathVisitorTest : TestCase() {

    private fun action(node: String, target: String) = RtlumeHierarchyPanel.hierPathAction(node, target)

    fun testExactMatchInterrupts() {
        assertEquals(Action.INTERRUPT, action("top.u1", "top.u1"))
    }

    fun testAncestorAcrossDotContinues() {
        assertEquals(Action.CONTINUE, action("top", "top.u1"))
        assertEquals(Action.CONTINUE, action("top.u1", "top.u1.x"))
    }

    fun testAncestorAcrossBracketContinues() {
        assertEquals(Action.CONTINUE, action("top.arr", "top.arr[0]"))
        assertEquals(Action.CONTINUE, action("top.arr[0]", "top.arr[0][1]"))
        assertEquals(Action.CONTINUE, action("top.arr[0]", "top.arr[0].x"))
    }

    fun testSharedPrefixThatIsNotAnAncestorSkips() {
        assertEquals(Action.SKIP_CHILDREN, action("top.u1", "top.u10"))
        assertEquals(Action.SKIP_CHILDREN, action("top.u1", "top.u10.x"))
        assertEquals(Action.SKIP_CHILDREN, action("top.u10", "top.u1"))
    }

    fun testUnrelatedNodeSkips() {
        assertEquals(Action.SKIP_CHILDREN, action("top.a", "top.b"))
    }
}
