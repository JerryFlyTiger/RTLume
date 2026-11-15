package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase

class WaveUrlMapperTest : TestCase() {

    private val origin = "http://127.0.0.1:1234"

    private fun mapper(registry: WaveFileRegistry = WaveFileRegistry(), owner: Any = Any()) =
        WaveUrlMapper(origin, registry, owner)

    fun testRoundTripIncludingOddNames() {
        val m = mapper()
        for (p in listOf(
            "/tmp/a.fst",
            "/tmp/with space.vcd",
            "/tmp/hash#name.vcd",
            "/tmp/q?mark.vcd",
            "/tmp/100%.vcd",
            "/tmp/plus+sign.vcd",
            "/tmp/波形.fst",
        )) {
            assertEquals(p, m.pathFor(m.urlFor(p)))
        }
    }

    fun testUrlShape() {
        val m = mapper()
        val url = m.urlFor("/tmp/with space#x?.vcd")
        assertTrue(url, Regex("http://127\\.0\\.0\\.1:1234/w/[0-9a-f]{32}/with%20space%23x%3F\\.vcd").matches(url))
    }

    fun testForeignUrlIsNull() {
        val m = mapper()
        m.urlFor("/tmp/a.fst")
        assertNull(m.pathFor("$origin/w/${"0".repeat(32)}/a.fst"))
        assertNull(m.pathFor("/tmp/a.fst"))
        assertNull(m.pathFor(""))
    }

    fun testOtherMappersUrlIsNull() {
        val registry = WaveFileRegistry()
        val a = mapper(registry)
        val b = mapper(registry)
        assertNull(b.pathFor(a.urlFor("/tmp/a.fst")))
    }

    fun testPathForIsNullAfterOwnerReleased() {
        val registry = WaveFileRegistry()
        val owner = Any()
        val m = mapper(registry, owner)
        val url = m.urlFor("/tmp/a.fst")
        assertEquals("/tmp/a.fst", m.pathFor(url))
        registry.release(owner)
        assertNull(m.pathFor(url))
    }

    fun testUrlForOddPathDoesNotThrow() {
        val m = mapper()
        val url = m.urlFor("/tmp/a\u0000b.vcd")
        assertTrue(url, url.endsWith("/a%00b.vcd"))
    }

    fun testNulPathRoundTrips() {
        val m = mapper()
        val odd = "/tmp/a\u0000b.vcd"
        assertEquals(odd, m.pathFor(m.urlFor(odd)))
    }

    fun testUrlForTwiceIsSame() {
        val m = mapper()
        assertEquals(m.urlFor("/tmp/a.fst"), m.urlFor("/tmp/a.fst"))
    }

    fun testRegistersWithRegistry() {
        val registry = WaveFileRegistry()
        val m = mapper(registry)
        val token = m.urlFor("/tmp/a.fst").substringAfter("/w/").substringBefore('/')
        assertEquals(java.nio.file.Paths.get("/tmp/a.fst"), registry.resolve(token))
    }
}
