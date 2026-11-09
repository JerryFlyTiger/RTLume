package dev.rtlume.lsp

import org.junit.Assert.fail
import org.junit.Test
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket

/**
 * Guards M24-B: [RtlumeFakeLspServer] must own its loopback port exclusively.
 *
 * With a wildcard bind, macOS allows a second bind of the same port on
 * `127.0.0.1`, so this test goes red on regression. Linux also refuses that
 * second bind after a wildcard bind, so only macOS can catch the regression.
 */
class RtlumeFakeLspServerBindTest {

    @Test
    fun fakeServerOwnsItsLoopbackPortExclusively() {
        val server = RtlumeFakeLspServer()
        try {
            try {
                val second = ServerSocket(server.port, 50, InetAddress.getLoopbackAddress())
                second.close()
                fail("fake server does not own loopback port ${server.port} exclusively: a second bind on 127.0.0.1 succeeded")
            } catch (expected: BindException) {
                // expected: the port is exclusively held by the fake server
            }
        } finally {
            server.stop()
        }
    }
}
