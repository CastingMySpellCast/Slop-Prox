package dev.proxmark.pocket

import dev.proxmark.pocket.transport.NetworkEndpoint
import dev.proxmark.pocket.transport.NetworkProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class NetworkEndpointTest {
    private fun parse(protocol: NetworkProtocol, host: String, port: String = "", path: String = "", bind: String = "") =
        NetworkEndpoint.parse(protocol, host, port, path, bind)

    @Test
    fun whatTheUserTypesBecomesTheClientsPortSpec() {
        assertEquals("tcp:192.168.4.1:18888", parse(NetworkProtocol.TCP, " 192.168.4.1 ").portSpec)
        assertEquals("tcp:pm3.local:7", parse(NetworkProtocol.TCP, "pm3.local:7").portSpec)
        assertEquals("udp:10.0.0.2:5000", parse(NetworkProtocol.UDP, "10.0.0.2", "5000").portSpec)
        assertEquals("tcp:[fd00::1]:18888", parse(NetworkProtocol.TCP, "fd00::1").portSpec)
        assertEquals("tcp:[fd00::1]:9", parse(NetworkProtocol.TCP, "[fd00::1]:9").portSpec)
        assertEquals("ws://relay.example:80", parse(NetworkProtocol.WEBSOCKET, "relay.example").portSpec)
        assertEquals("ws://relay.example:8080/pm3/1", parse(NetworkProtocol.WEBSOCKET, "relay.example:8080/pm3/1").portSpec)
        assertEquals("ws://relay.example:80/a", parse(NetworkProtocol.WEBSOCKET, "relay.example", path = "a").portSpec)
        assertEquals(
            "tcp:10.0.0.2:18888,bind=10.0.0.9:4000",
            parse(NetworkProtocol.TCP, "10.0.0.2", bind = "10.0.0.9:4000").portSpec
        )
        // a whole port spec pasted into the host field wins over the chosen protocol
        assertEquals("udp:10.0.0.2:5000", parse(NetworkProtocol.TCP, "udp:10.0.0.2:5000").portSpec)
    }

    @Test
    fun whatTheClientWouldMisreadIsRefused() {
        for (host in listOf("", "a b", "host;hw reset", "x\"y", "it's", "[fd00::1", "tcp:ws://x", "a,bind=1")) {
            assertThrows(host, IllegalArgumentException::class.java) { parse(NetworkProtocol.TCP, host) }
        }
        for (port in listOf("0", "65536", "-1", "80;")) {
            assertThrows(port, IllegalArgumentException::class.java) { parse(NetworkProtocol.TCP, "10.0.0.2", port) }
        }
        for (path in listOf("/a b", "/a;hw reset", "/a,bind=1", "/\"x")) {
            assertThrows(path, IllegalArgumentException::class.java) {
                parse(NetworkProtocol.WEBSOCKET, "relay.example", path = path)
            }
        }
        for (bind in listOf("a b", ";", "10.0.0.1:99999")) {
            assertThrows(bind, IllegalArgumentException::class.java) {
                parse(NetworkProtocol.TCP, "10.0.0.2", bind = bind)
            }
        }
    }

    @Test
    fun aRememberedConnectionComesBackAsItWas() {
        val endpoints = listOf(
            parse(NetworkProtocol.TCP, "192.168.4.1"),
            parse(NetworkProtocol.UDP, "fd00::1", "5000"),
            parse(NetworkProtocol.WEBSOCKET, "relay.example", "8080", "/pm3", "10.0.0.9")
        )
        for (endpoint in endpoints) {
            assertEquals(endpoint, NetworkEndpoint.fromSaved(endpoint.portSpec, endpoint.port))
        }
        // older versions stored the bare host of a TCP reader
        assertEquals(parse(NetworkProtocol.TCP, "192.168.4.1", "7"), NetworkEndpoint.fromSaved("192.168.4.1", 7))
        assertNull(NetworkEndpoint.fromPortSpec("/dev/ttyACM0"))
    }
}
