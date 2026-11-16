package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase

class ViewerChannelRegistryTest : TestCase() {

    private val nop = object : ViewerChannel.Listener {
        override fun onReady(vt: String) {}
        override fun onMessage(vt: String, json: String) {}
        override fun onLog(vt: String, text: String) {}
    }

    fun testVtShapeAndDistinct() {
        val r = ViewerChannelRegistry()
        val a = r.open(nop)!!
        val b = r.open(nop)!!
        assertTrue(a.vt, Regex("[0-9a-f]{32}").matches(a.vt))
        assertTrue(ViewerChannelRegistry.isVtShape(a.vt))
        assertFalse(a.vt == b.vt)
        r.closeAll()
    }

    fun testGetFindsChannel() {
        val r = ViewerChannelRegistry()
        val a = r.open(nop)!!
        assertSame(a, r.get(a.vt))
        assertNull(r.get("0".repeat(32)))
        r.closeAll()
    }

    fun testCloseRemovesAndClosesChannel() {
        val r = ViewerChannelRegistry()
        val a = r.open(nop)!!
        r.close(a.vt)
        assertNull(r.get(a.vt))
        assertTrue(a.isClosed)
        assertEquals(0, r.size)
        r.close(a.vt)
    }

    fun testCapacity() {
        val r = ViewerChannelRegistry(maxChannels = 2)
        val a = r.open(nop)!!
        r.open(nop)!!
        assertNull(r.open(nop))
        r.close(a.vt)
        assertNotNull(r.open(nop))
        assertEquals(2, r.size)
        r.closeAll()
    }

    fun testChannelClosedDirectlyIsPruned() {
        val r = ViewerChannelRegistry(maxChannels = 2)
        val a = r.open(nop)!!
        val b = r.open(nop)!!
        a.close()
        b.close()
        assertNull(r.get(a.vt))
        assertEquals(0, r.size)
        assertNotNull(r.open(nop))
        assertNotNull(r.open(nop))
        assertEquals(2, r.size)
        r.closeAll()
    }

    fun testOpenPrunesDirectlyClosedBeforeCapacityCheck() {
        val r = ViewerChannelRegistry(maxChannels = 2)
        val a = r.open(nop)!!
        r.open(nop)!!
        a.close()
        assertNotNull(r.open(nop))
        r.closeAll()
    }

    fun testCloseAll() {
        val r = ViewerChannelRegistry(maxChannels = 2)
        val a = r.open(nop)!!
        val b = r.open(nop)!!
        r.closeAll()
        assertEquals(0, r.size)
        assertTrue(a.isClosed)
        assertTrue(b.isClosed)
        assertNotNull(r.open(nop))
        r.closeAll()
    }

    fun testIsVtShape() {
        assertTrue(ViewerChannelRegistry.isVtShape("0123456789abcdef".repeat(2)))
        assertFalse(ViewerChannelRegistry.isVtShape("0".repeat(31)))
        assertFalse(ViewerChannelRegistry.isVtShape("0".repeat(33)))
        assertFalse(ViewerChannelRegistry.isVtShape("A".repeat(32)))
        assertFalse(ViewerChannelRegistry.isVtShape("g".repeat(32)))
        assertFalse(ViewerChannelRegistry.isVtShape(""))
    }

    fun testGetRejectsOddStrings() {
        val r = ViewerChannelRegistry()
        r.open(nop)
        assertNull(r.get("../x"))
        assertNull(r.get(""))
        assertNull(r.get("a/b"))
        r.closeAll()
    }
}
