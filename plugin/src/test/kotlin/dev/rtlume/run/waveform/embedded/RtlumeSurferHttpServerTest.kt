package dev.rtlume.run.waveform.embedded

import junit.framework.TestCase
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

class RtlumeSurferHttpServerTest : TestCase() {

    private var service: RtlumeSurferHttpServer? = null

    override fun tearDown() {
        try {
            service?.dispose()
        } finally {
            super.tearDown()
        }
    }

    fun testStartDisposeAndPortClosed() {
        val s = RtlumeSurferHttpServer()
        service = s
        val origin = s.ensureStarted()
        assertNotNull(origin)
        val port = URI(origin!!).port
        s.dispose()
        assertNull(s.ensureStarted())
        try {
            Socket().use { it.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000) }
            fail("port $port still accepts connections after dispose")
        } catch (expected: ConnectException) {
            // closed
        }
    }
}
