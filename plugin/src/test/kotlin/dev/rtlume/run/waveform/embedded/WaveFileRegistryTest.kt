package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase
import java.nio.file.Paths

class WaveFileRegistryTest : TestCase() {

    fun testSameOwnerAndPathGivesSameToken() {
        val r = WaveFileRegistry()
        val o = Any()
        assertEquals(r.register(o, "/a/b.fst"), r.register(o, "/a/b.fst"))
    }

    fun testDifferentOwnersGetDifferentTokens() {
        val r = WaveFileRegistry()
        assertFalse(r.register(Any(), "/a/b.fst") == r.register(Any(), "/a/b.fst"))
    }

    fun testDifferentPathsGetDifferentTokens() {
        val r = WaveFileRegistry()
        val o = Any()
        assertFalse(r.register(o, "/a/b.fst") == r.register(o, "/a/c.fst"))
    }

    fun testTokenShape() {
        val r = WaveFileRegistry()
        val token = r.register(Any(), "/a/b.fst")
        assertTrue(token, Regex("[0-9a-f]{32}").matches(token))
        assertTrue(WaveFileRegistry.isTokenShape(token))
        assertFalse(WaveFileRegistry.isTokenShape(token.uppercase()))
        assertFalse(WaveFileRegistry.isTokenShape(token.dropLast(1)))
    }

    fun testResolve() {
        val r = WaveFileRegistry()
        val token = r.register(Any(), "/a/b.fst")
        assertEquals(Paths.get("/a/b.fst"), r.resolve(token))
        assertNull(r.resolve("0".repeat(32)))
    }

    fun testOddPathDoesNotThrowAndNeverResolves() {
        val r = WaveFileRegistry()
        val o = Any()
        val token = r.register(o, "/tmp/a\u0000b.vcd")
        assertTrue(WaveFileRegistry.isTokenShape(token))
        assertNull(r.resolve(token))
        assertTrue(r.isRegistered(token))
        assertEquals(token, r.register(o, "/tmp/a\u0000b.vcd"))
        r.release(o)
        assertFalse(r.isRegistered(token))
    }

    fun testReleaseOnlyClearsOwnTokens() {
        val r = WaveFileRegistry()
        val o1 = Any()
        val o2 = Any()
        val t1 = r.register(o1, "/a/b.fst")
        val t1b = r.register(o1, "/a/c.fst")
        val t2 = r.register(o2, "/a/b.fst")
        r.release(o1)
        assertNull(r.resolve(t1))
        assertNull(r.resolve(t1b))
        assertEquals(Paths.get("/a/b.fst"), r.resolve(t2))
    }

    fun testReRegisterAfterReleaseGivesFreshToken() {
        val r = WaveFileRegistry()
        val o = Any()
        val t = r.register(o, "/a/b.fst")
        r.release(o)
        val t2 = r.register(o, "/a/b.fst")
        assertFalse(t == t2)
        assertNull(r.resolve(t))
    }

    fun testBaseNameOf() {
        assertEquals("b.vcd", WaveFileRegistry.baseNameOf("/a/b.vcd"))
        assertEquals("b.vcd", WaveFileRegistry.baseNameOf("b.vcd"))
        assertEquals("/a/b/", WaveFileRegistry.baseNameOf("/a/b/"))
        assertEquals("", WaveFileRegistry.baseNameOf(""))
        assertEquals("/", WaveFileRegistry.baseNameOf("/"))
    }
}
