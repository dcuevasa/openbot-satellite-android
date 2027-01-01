package ai.openbot.satellite.feature.ha

import ai.openbot.satellite.core.contracts.HaAssistOutcome
import ai.openbot.satellite.core.contracts.HaIntegrationLinkState
import ai.openbot.satellite.feature.ha.esphome.proto.HelloRequest
import ai.openbot.satellite.feature.ha.esphome.proto.HelloResponse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Socket

private fun hex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

class EspHomeNoiseTest {
    private val psk = ByteArray(32) { it.toByte() }

    @Test
    fun x25519MatchesRfc7748Vector() {
        // RFC 7748 section 6.1 (Alice private x Bob public).
        val alicePrivate = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val bobPublic = hex("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        assertArrayEquals(
            hex("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"),
            Curve25519.computeSharedSecret(alicePrivate, bobPublic)
        )
    }

    @Test
    fun chachaPolyMatchesRfc8439VectorAndRejectsTampering() {
        val key = hex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
        val nonce = hex("070000004041424344454647")
        val aad = hex("50515253c0c1c2c3c4c5c6c7")
        val plain = ("Ladies and Gentlemen of the class of '99: If I could offer you only one tip " +
            "for the future, sunscreen would be it.").toByteArray()
        val sealed = ChaCha20Poly1305.encrypt(key, nonce, aad, plain)
        assertArrayEquals(
            hex("1ae10b594f09e26a7e902ecbd0600691"),
            sealed.copyOfRange(sealed.size - 16, sealed.size)
        )
        assertArrayEquals(plain, ChaCha20Poly1305.decrypt(key, nonce, aad, sealed))
        sealed[0] = (sealed[0].toInt() xor 1).toByte()
        assertThrows(SecurityException::class.java) { ChaCha20Poly1305.decrypt(key, nonce, aad, sealed) }
    }

    @Test
    fun handshakeYieldsMatchingTransportCiphers() {
        val client = NoiseNNpsk0Handshake(NoiseNNpsk0Handshake.Role.INITIATOR, psk)
        val server = NoiseNNpsk0Handshake(NoiseNNpsk0Handshake.Role.RESPONDER, psk)
        server.readMessage(client.writeMessage(ByteArray(0)).first)
        val (reply, serverPair) = server.writeMessage(ByteArray(0))
        val clientPair = client.readMessage(reply).second!!

        repeat(2) { index ->
            val frame = EspHomeFrameCodec.encodeEncryptedPacket(clientPair.encryptCipher, 7 + index, byteArrayOf(1, 2))
            val packet = EspHomeFrameCodec.decodeEncryptedPacket(serverPair!!.decryptCipher, frame.copyOfRange(3, frame.size))
            assertEquals(7 + index, packet.messageType)
            assertArrayEquals(byteArrayOf(1, 2), packet.payload)
        }
    }

    @Test
    fun wrongPskIsRejected() {
        val client = NoiseNNpsk0Handshake(NoiseNNpsk0Handshake.Role.INITIATOR, ByteArray(32) { 9 })
        val server = NoiseNNpsk0Handshake(NoiseNNpsk0Handshake.Role.RESPONDER, psk)
        assertThrows(SecurityException::class.java) { server.readMessage(client.writeMessage(ByteArray(0)).first) }
    }

    @Test
    fun pskMustBe32Bytes() {
        assertEquals(32, NoiseNNpsk0Handshake.decodeNoisePsk(NoiseNNpsk0Handshake.generateNoisePskBase64()).size)
        assertThrows(IllegalArgumentException::class.java) { NoiseNNpsk0Handshake.decodeNoisePsk("c2hvcnQ=") }
        assertThrows(IllegalArgumentException::class.java) { NoiseNNpsk0Handshake.decodeNoisePsk("") }
    }

    @Test
    fun oversizedPlaintextPacketIsRefusedBeforeAllocation() {
        // varint length 2^28, message type 1
        val wire = byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x01, 0x01)
        assertThrows(IOException::class.java) {
            EspHomeFrameCodec.readPlaintextPacket(ByteArrayInputStream(wire))
        }
    }
}

class EspHomeServerLoopbackTest {
    private val pskBase64 = NoiseNNpsk0Handshake.generateNoisePskBase64()

    private fun EspHomeNativeApiServer.startNoise() =
        start(0, "orbit-test", "Orbit Test", "Lab", "02:00:00:00:00:02", true, pskBase64)

    @Test
    fun encryptedHelloRoundTripsAndStopClosesListener() {
        val server = EspHomeNativeApiServer()
        server.startNoise()
        val port = server.boundPort!!
        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5_000
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                val client = NoiseNNpsk0Handshake(
                    NoiseNNpsk0Handshake.Role.INITIATOR,
                    NoiseNNpsk0Handshake.decodeNoisePsk(pskBase64)
                )
                fun readFrame(): ByteArray {
                    assertEquals(EspHomeFrameCodec.PREAMBLE_NOISE, input.read())
                    return EspHomeFrameCodec.readNoiseFrameBody(input)
                }

                output.write(EspHomeFrameCodec.encodeNoiseFrame(ByteArray(0)))
                assertTrue(String(readFrame()).contains("orbit-test"))
                output.write(EspHomeFrameCodec.encodeNoiseFrame(byteArrayOf(0) + client.writeMessage(ByteArray(0)).first))
                val reply = readFrame()
                assertEquals(0, reply[0].toInt())
                val pair = client.readMessage(reply.copyOfRange(1, reply.size)).second!!

                val hello = HelloRequest.newBuilder().setClientInfo("unit-test").build().toByteArray()
                output.write(EspHomeFrameCodec.encodeEncryptedPacket(pair.encryptCipher, EspHomeMessageIds.HELLO_REQUEST, hello))
                val packet = EspHomeFrameCodec.decodeEncryptedPacket(pair.decryptCipher, readFrame())
                assertEquals(EspHomeMessageIds.HELLO_RESPONSE, packet.messageType)
                assertEquals("orbit-test", HelloResponse.parseFrom(packet.payload).name)
            }
        } finally {
            server.stop()
        }
        assertNull(server.boundPort)
        assertThrows(IOException::class.java) { Socket("127.0.0.1", port).close() }
    }

    @Test
    fun plaintextClientIsDroppedWhenEncryptionRequired() {
        val server = EspHomeNativeApiServer()
        server.startNoise()
        try {
            Socket("127.0.0.1", server.boundPort!!).use { socket ->
                socket.soTimeout = 5_000
                socket.getOutputStream().write(
                    EspHomeFrameCodec.encodePlaintextPacket(EspHomeMessageIds.HELLO_REQUEST, ByteArray(0))
                )
                val closed = runCatching { socket.getInputStream().read() }.getOrDefault(-1)
                assertEquals(-1, closed)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun encryptionWithoutPskDoesNotStart() {
        val server = EspHomeNativeApiServer()
        assertThrows(IllegalStateException::class.java) {
            server.start(0, "n", "f", "r", "02:00:00:00:00:02", true, null)
        }
        assertNull(server.boundPort)
    }
}

class WyomingTest {
    @Test
    fun codecKeepsBinaryPayloadContainingNewlines() {
        val pcm = byteArrayOf(10, 0, 10, 13, 127)
        val wire = WyomingEventCodec.encode(
            WyomingEvent("audio-chunk", buildJsonObject { put("rate", 16_000) }, pcm)
        ) + WyomingEventCodec.encode(WyomingEvent("audio-stop"))
        val input = ByteArrayInputStream(wire)
        val chunk = WyomingEventCodec.readEvent(input)!!
        assertEquals("16000", chunk.data["rate"]!!.jsonPrimitive.content)
        assertArrayEquals(pcm, chunk.payload)
        assertEquals("audio-stop", WyomingEventCodec.readEvent(input)!!.type)
        assertNull(WyomingEventCodec.readEvent(input))
    }

    @Test
    fun truncatedPayloadThrows() {
        val wire = WyomingEventCodec.encode(WyomingEvent("audio-chunk", payload = ByteArray(8)))
        assertThrows(IOException::class.java) {
            WyomingEventCodec.readEvent(ByteArrayInputStream(wire.copyOf(wire.size - 1)))
        }
    }

    @Test
    fun satelliteAnswersDescribeWithInfo() = runBlocking {
        val server = WyomingSatelliteServer()
        server.start(0, setOf(InetAddress.getByName("127.0.0.1")))
        try {
            val (ok, message) = WyomingEndpointProber.probe(WyomingHostPort("127.0.0.1", server.boundPort!!))
            assertTrue(message, ok)
        } finally {
            server.stop()
        }
        assertNull(server.boundPort)
    }

    @Test
    fun hostPortParsing() {
        assertEquals(WyomingHostPort("piper.local", 10200), WyomingHostPort.parse("tcp://piper.local", 10200))
        assertEquals(WyomingHostPort("10.0.0.2", 1234), WyomingHostPort.parse("10.0.0.2:1234", 10200))
        assertNull(WyomingHostPort.parse("host:99999", 10200))
    }
}

class HaWebSocketTest {
    private class FakeHa(private val acceptedToken: String) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send("""{"type":"auth_required"}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val id = Regex("\"id\":(\\d+)").find(text)?.groupValues?.get(1)
            when {
                "\"type\":\"auth\"" in text -> webSocket.send(
                    if (acceptedToken in text) """{"type":"auth_ok","ha_version":"2026.1"}"""
                    else """{"type":"auth_invalid"}"""
                )
                "get_states" in text -> webSocket.send(
                    """{"id":$id,"type":"result","success":true,"result":[{"entity_id":"light.desk","state":"on","attributes":{"friendly_name":"Desk Lamp"}}]}"""
                )
                "assist_pipeline/run" in text -> {
                    val type = if ("light" in text) "action_done" else "error"
                    webSocket.send("""{"id":$id,"type":"result","success":true,"result":null}""")
                    webSocket.send(
                        """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"intent_output":{"response":{"response_type":"$type","speech":{"plain":{"speech":"Done"}}}}}}}"""
                    )
                }
            }
        }
    }

    private fun withClient(token: String, block: (HaWebSocketClient) -> Unit) {
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(FakeHa("good-token")))
        server.start()
        val http = OkHttpClient()
        val client = HaWebSocketClient(http, { token })
        try {
            client.connect(server.url("/").toString(), allowInsecureLocal = true)
            block(client)
        } finally {
            client.disconnect()
            http.dispatcher.executorService.shutdown()
            runCatching { server.shutdown() }
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("condition not met in 5s", condition())
    }

    @Test
    fun authLoadsEntitiesAndAssistHandlesOrEscalates() = withClient("good-token") { client ->
        await { client.isConnected() && client.currentEntities().isNotEmpty() }
        val desk = client.currentEntities().getValue("light.desk")
        assertEquals("Desk Lamp", desk.friendlyName)
        assertTrue(desk.isOn)
        runBlocking {
            val handled = client.runAssistFastPath("turn off the light")
            assertEquals("Done", (handled as HaAssistOutcome.Handled).replyText)
            assertTrue(client.runAssistFastPath("write me a poem") is HaAssistOutcome.Escalate)
        }
    }

    @Test
    fun invalidTokenEndsInAuthError() = withClient("bad-token") { client ->
        await { client.currentLinkState() == HaIntegrationLinkState.AUTH_ERROR }
        assertFalse(client.isConnected())
    }

    @Test
    fun urlNormalization() {
        assertEquals("wss://ha.example/api/websocket", HaWebSocketClient.normalizeWebSocketUrl("https://ha.example/"))
        assertEquals("wss://ha:8123/api/websocket", HaWebSocketClient.normalizeWebSocketUrl("ha:8123"))
        assertNull(HaWebSocketClient.normalizeWebSocketUrl("  "))
    }
}

class HaGatingAndRedactionTest {
    private class RecordingPublisher : HaDiscoveryPublisher {
        var starts = 0
        override fun startAdvertising(advertisement: HaDiscoveryAdvertisement) {
            starts++
        }

        override fun stopAdvertising() = Unit
    }

    @Test
    fun disabledCoordinatorOpensNothingAndReadsNoSecrets() {
        val publisher = RecordingPublisher()
        var secretReads = 0
        val coordinator = HaProtocolCoordinator(
            httpClient = OkHttpClient(),
            secretGetter = { secretReads++; null },
            knownSecretsProvider = { emptyList() },
            discoveryPublisher = publisher
        )
        coordinator.applySettings(HaIntegrationSettings(wsUrl = "http://ha.invalid", wyomingSatelliteEnabled = true))
        assertEquals(HaIntegrationLinkState.DISABLED, coordinator.linkState())
        assertNull(coordinator.boundEspHomePort)
        assertNull(coordinator.boundWyomingPort)
        assertEquals(0, publisher.starts)
        assertEquals(0, secretReads)
    }

    @Test
    fun settingsDefaultToDisabledAndRejectPrivilegedPorts() {
        val settings = HaIntegrationSettings.fromModuleSettings(mapOf(HaSettingKeys.ESPHOME_PORT to "80"))
        assertFalse(settings.enabled)
        assertTrue(settings.requireNoiseEncryption)
        assertEquals(6053, settings.esphomePort)
    }

    @Test
    fun secretsAreMaskedAndRedacted() {
        val token = "abcdefghijklmnopqrstuvwxyz0123456789"
        assertFalse(HaCredentialScrubber.maskSecret(token).contains(token))
        val line = HaCredentialScrubber.redact("""{"access_token":"$token"} Bearer $token""", listOf(token))
        assertNotNull(line)
        assertFalse(line, line.contains(token))
    }
}
