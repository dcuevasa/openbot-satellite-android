package ai.openbot.satellite.feature.ha

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress
import java.net.Socket

class WyomingAccessTest {
    @Test
    fun unlistedPeerIsDisconnected() {
        val server = WyomingSatelliteServer()
        server.start(0, setOf(InetAddress.getByName("192.0.2.1")))
        try {
            Socket("127.0.0.1", server.boundPort!!).use { socket ->
                socket.soTimeout = 5_000
                val reply = runCatching {
                    WyomingEventCodec.writeEvent(socket.getOutputStream(), WyomingEvent("describe"))
                    socket.getInputStream().read()
                }.getOrDefault(-1)
                assertEquals(-1, reply)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun emptyAllowListDoesNotStart() {
        val server = WyomingSatelliteServer()
        assertThrows(IllegalArgumentException::class.java) { server.start(0, emptySet()) }
        assertEquals(null, server.boundPort)
    }

    @Test
    fun allowListDefaultsToHomeAssistantHost() {
        assertEquals(listOf("ha.local"), HaIntegrationSettings(wsUrl = "https://ha.local:8123").wyomingAllowedHosts())
        assertEquals(listOf("10.0.0.5"), HaIntegrationSettings(wsUrl = "10.0.0.5:8123").wyomingAllowedHosts())
        assertEquals(
            listOf("a", "b"),
            HaIntegrationSettings(wsUrl = "ha.local", wyomingAllowedClients = " a, b ").wyomingAllowedHosts()
        )
        assertEquals(emptyList<String>(), HaIntegrationSettings().wyomingAllowedHosts())
    }
}
