package ai.openbot.satellite.feature.ha

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom

private fun hex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")

/** Published Noise_NNpsk0_25519_ChaChaPoly_SHA256 transcript (cacophony test vectors). */
class NoiseTranscriptVectorTest {
    private fun fixed(bytes: ByteArray) = object : SecureRandom() {
        override fun nextBytes(out: ByteArray) {
            bytes.copyInto(out)
        }
    }

    @Test
    fun matchesCacophonyVector() {
        val psk = hex("54686973206973206d7920417573747269616e20706572737065637469766521")
        val prologue = hex("4a6f686e2047616c74")
        val initiator = NoiseNNpsk0Handshake(
            NoiseNNpsk0Handshake.Role.INITIATOR, psk, prologue,
            fixed(hex("893e28b9dc6ca8d611ab664754b8ceb7bac5117349a4439a6b0569da977c464a"))
        )
        val responder = NoiseNNpsk0Handshake(
            NoiseNNpsk0Handshake.Role.RESPONDER, psk, prologue,
            fixed(hex("bbdb4cdbd309f1a1f2e1456967fe288cadd6f712d65dc7b7793d5e63da6b375b"))
        )

        val first = initiator.writeMessage(hex("4c756477696720766f6e204d69736573")).first
        assertArrayEquals(
            hex("ca35def5ae56cec33dc2036731ab14896bc4c75dbb07a61f879f8e3afa4c794479b962b8aff8485742ac32f905ba45369e2465fb59e138a93d67a0d1266b6a54"),
            first
        )
        responder.readMessage(first)
        val (second, responderPair) = responder.writeMessage(hex("4d757272617920526f746862617264"))
        assertArrayEquals(
            hex("95ebc60d2b1fa672c1f46a8aa265ef51bfe38e7ccb39ec5be34069f144808843d6062704d5a9c422a8e834423f8c1feada7e8d0d910a1a2cd030fb584221e3"),
            second
        )
        val initiatorPair = initiator.readMessage(second).second!!
        assertArrayEquals(
            hex("e632c3763d7669067383433197a3baddf146e9e70ad4b4e9e59e0f"),
            initiatorPair.encryptCipher.encryptPacket(hex("462e20412e20486179656b"))
        )
        assertArrayEquals(
            hex("64c6bee32ea91c8474bb4c21d7a700109ad45af77b29764ba5eb1e"),
            responderPair!!.encryptCipher.encryptPacket(hex("4361726c204d656e676572"))
        )
    }
}

class HaTransportPolicyTest {
    @Test
    fun tokenNeedsTlsUnlessInsecureLoopbackIsAllowed() {
        assertNull(HaNetworkPolicy.tokenTransportError("wss://192.168.1.10/api/websocket", false))
        assertNotNull(HaNetworkPolicy.tokenTransportError("ws://127.0.0.1:8123/api/websocket", false))
        assertNull(HaNetworkPolicy.tokenTransportError("ws://127.0.0.1:8123/api/websocket", true))
        assertNotNull(HaNetworkPolicy.tokenTransportError("ws://192.168.1.10:8123/api/websocket", true))
        assertNotNull(HaNetworkPolicy.tokenTransportError("ws://8.8.8.8/api/websocket", true))
    }

    @Test
    fun cleartextClientNeverReadsTheTokenByDefault() {
        var reads = 0
        val client = HaWebSocketClient(OkHttpClient(), { reads++; "secret" })
        client.connect("http://127.0.0.1:1")
        assertEquals(0, reads)
        assertFalse(client.isConnected())
    }

    @Test
    fun tailscaleRange() {
        assertTrue(HaNetworkPolicy.isTailscaleRange(InetAddress.getByName("100.64.0.1")))
        assertTrue(HaNetworkPolicy.isTailscaleRange(InetAddress.getByName("fd7a:115c:a1e0::1")))
        assertFalse(HaNetworkPolicy.isTailscaleRange(InetAddress.getByName("100.128.0.1")))
        assertFalse(HaNetworkPolicy.isTailscaleRange(InetAddress.getByName("192.168.0.1")))
    }

    @Test
    fun mdnsIsOffUnlessChosen() {
        assertFalse(HaIntegrationSettings.fromModuleSettings(mapOf(HaSettingKeys.ENABLED to "true")).mdnsEnabled)
    }
}

class HaMediaFetcherTest {
    private val wav = WyomingWavHelper.encodePcm16MonoWav(ByteArray(64))

    private fun audio(bytes: ByteArray, type: String = "audio/wav") =
        MockResponse().setHeader("Content-Type", type).setBody(Buffer().write(bytes))

    private fun withServer(block: (MockWebServer, String) -> Unit) {
        val server = MockWebServer()
        server.start()
        try {
            block(server, "http://127.0.0.1:${server.port}")
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun fetchesWavOnlyFromTheConfiguredOrigin() = withServer { server, origin ->
        val fetcher = HaMediaFetcher(OkHttpClient())
        server.enqueue(audio(wav))
        assertArrayEquals(wav, fetcher.fetch("$origin/a.wav", origin, true))
        assertNull(fetcher.fetch("http://127.0.0.1:1/a.wav", origin, true))
        assertNull(fetcher.fetch("http://example.com/a.wav", origin, true))
        assertNull("cleartext needs the opt-in", fetcher.fetch("$origin/a.wav", origin, false))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun rejectsRedirectsNonAudioAndOversizedBodies() = withServer { server, origin ->
        val fetcher = HaMediaFetcher(OkHttpClient(), maxBytes = 200)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "$origin/b.wav"))
        server.enqueue(audio(wav, "text/html"))
        server.enqueue(audio(ByteArray(100)))
        server.enqueue(audio(WyomingWavHelper.encodePcm16MonoWav(ByteArray(400))))
        server.enqueue(audio(WyomingWavHelper.encodePcm16MonoWav(ByteArray(400))).setChunkedBody(Buffer().write(WyomingWavHelper.encodePcm16MonoWav(ByteArray(400))), 64))
        repeat(5) { assertNull(fetcher.fetch("$origin/a.wav", origin, true)) }
        assertEquals(5, server.requestCount)
    }
}

class WyomingHardeningTest {
    private class Peer(port: Int) : AutoCloseable {
        private val socket = Socket("127.0.0.1", port).apply { soTimeout = 5_000 }
        private val input = BufferedInputStream(socket.getInputStream())
        fun send(event: WyomingEvent) = WyomingEventCodec.writeEvent(socket.getOutputStream(), event)
        fun next(): WyomingEvent? = runCatching { WyomingEventCodec.readEvent(input) }.getOrNull()
        override fun close() = socket.close()
    }

    private fun withServer(token: String? = null, block: (WyomingSatelliteServer, Int) -> Unit) {
        val server = WyomingSatelliteServer()
        server.start(0, setOf(LOOPBACK), authToken = token)
        try {
            block(server, server.boundPort!!)
        } finally {
            server.stop()
        }
    }

    @Test
    fun lanBindAddressIsRefused() {
        assertThrows(IllegalArgumentException::class.java) {
            WyomingSatelliteServer().start(0, setOf(LOOPBACK), bindAddress = InetAddress.getByName("0.0.0.0"))
        }
    }

    @Test
    fun tokenMustComeFirst() = withServer(token = "s3cret") { _, port ->
        Peer(port).use { it.send(WyomingEvent("describe")); assertNull(it.next()) }
        Peer(port).use {
            it.send(WyomingEvent("auth", buildJsonObject { put("token", "wrong") }))
            assertNull(it.next())
        }
        Peer(port).use {
            it.send(WyomingEvent("auth", buildJsonObject { put("token", "s3cret") }))
            it.send(WyomingEvent("describe"))
            assertEquals("info", it.next()?.type)
        }
    }

    @Test
    fun onlyOnePeerCanRunTheSatellite() = withServer { _, port ->
        Peer(port).use { first ->
            first.send(WyomingEvent("run-satellite"))
            assertEquals("satellite-connected", first.next()?.type)
            first.send(WyomingEvent("ping"))
            assertEquals("pong", first.next()?.type)
            Peer(port).use { second ->
                second.send(WyomingEvent("run-satellite"))
                assertNull(second.next())
            }
        }
    }

    @Test
    fun floodingPeerIsDisconnected() = withServer { _, port ->
        Peer(port).use { peer ->
            val ping = WyomingEventCodec.encode(WyomingEvent("ping"))
            runCatching { repeat(1_100) { peer.send(WyomingEvent("ping")) } }
            var pongs = 0
            while (peer.next() != null) pongs++
            assertTrue("$pongs of 1100 (${ping.size} bytes each)", pongs < 1_100)
        }
    }

    @Test
    fun replyAudioFormatIsValidated() {
        fun format(rate: Int, channels: Int, width: Int) = WyomingAudioFormat.from(
            WyomingEvent("audio-start", buildJsonObject { put("rate", rate); put("channels", channels); put("width", width) })
        )
        assertNotNull(format(22_050, 1, 2))
        assertNull(format(1_000_000, 1, 2))
        assertNull(format(16_000, 8, 2))
        assertNull(format(16_000, 1, 4))
    }
}
