package dev.rtlume.hierarchy

import junit.framework.TestCase

/** PLAN.md M23 E3: which hierarchy nodes get an enabled Show Schematic / Show State Machines. */
class RtlumeDiagramTopRuleTest : TestCase() {

    fun testOnlyModuleInstanceWithDeclNameQualifies() {
        for (kind in RtlumeSlangKind.entries) {
            for (declKind in RtlumeDeclKind.entries + listOf(null)) {
                for (declName in listOf("m", null)) {
                    val item = RtlumeHierItem(kind = kind, instName = "inst", declName = declName, declKind = declKind)
                    val expected = if (kind == RtlumeSlangKind.INSTANCE && declKind == RtlumeDeclKind.MODULE) declName else null
                    assertEquals("kind=$kind declKind=$declKind declName=$declName", expected, diagramTopOrNull(item))
                }
            }
        }
    }

    fun testQualifyingNodeReturnsDeclNameNotInstName() {
        val item = RtlumeHierItem(RtlumeSlangKind.INSTANCE, "u_inst", declName = "m", declKind = RtlumeDeclKind.MODULE)
        assertEquals("m", diagramTopOrNull(item))
    }

    fun testNullItem() {
        assertNull(diagramTopOrNull(null))
    }
}
