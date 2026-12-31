package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.AgentDeltaConsumer
import ai.openbot.satellite.core.contracts.BackendProtocol
import ai.openbot.satellite.core.contracts.GatewayInboundEvent
import ai.openbot.satellite.core.contracts.GatewayLinkState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OpenBotGatewayProtocolAndBackoffTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun backoffScalesCapsAndResets() {
        val policy = ExponentialBackoffPolicy(
            baseDelayMs = 1_000L,
            maxDelayMs = 8_000L,
            multiplier = 2.0,
            jitterRatio = 0.0
        )
        assertEquals(1_000L, policy.nextDelayMs())
        assertEquals(2_000L, policy.nextDelayMs())
        assertEquals(4_000L, policy.nextDelayMs())
        assertEquals(8_000L, policy.nextDelayMs())
        assertEquals(8_000L, policy.nextDelayMs())
        assertEquals(5, policy.currentAttempt())
        policy.reset()
        assertEquals(0, policy.currentAttempt())
        assertEquals(1_000L, policy.nextDelayMs())
    }

    @Test
    fun binaryAudioFrameRoundTripsHeaderAndPcm() {
        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6)
        val encoded = GatewayEnvelopeCodec.encodeBinaryAudioFrame("abcd-ef01-2345-6789", pcm)
        assertEquals(GatewayEnvelopeCodec.BINARY_HEADER_BYTES + pcm.size, encoded.size)
        val decoded = GatewayEnvelopeCodec.decodeBinaryAudioFrame(encoded)
        assertNotNull(decoded)
        assertEquals("abcdef0123456789", decoded!!.corrIdHeader)
        assertArrayEquals(pcm, decoded.pcm16Le)
    }

    @Test
    fun widgetPushAndAnnounceEnvelopesParseCleanly() {
        val pushRaw = """
            {
              "v": 1, "id": "m1", "seq": 9, "corr_id": "c1", "ts": "2026-12-31T00:00:00Z",
              "device_id": "gw", "type": "widget.push",
              "payload": {
                "weather": {"location": "Studio", "temp_c": 21, "condition": "Clear", "high_c": 24, "low_c": 14, "icon": "SUN",
                  "forecast": [{"time": "15:00", "temp_c": 23, "icon": "SUN"}]},
                "agenda": [{"time": "16:00", "title": "Standup", "relative": "in 10m"}],
                "pinboard": {"title": "FOCUS", "badge": "Live", "body": "Deep work until 17:00", "accent_border": true}
              }
            }
        """.trimIndent()
        val pushEnv = GatewayEnvelopeCodec.decode(pushRaw)!!
        val pushEvent = GatewayEnvelopeCodec.parseInboundEvent(pushEnv) as GatewayInboundEvent.WidgetPush
        assertEquals("Studio", pushEvent.weather?.location)
        assertEquals(21, pushEvent.weather?.currentTempCelsius)
        assertEquals(1, pushEvent.agenda?.size)
        assertEquals("FOCUS", pushEvent.pinboard?.title)
        assertTrue(pushEvent.pinboard?.accentBorder == true)

        val askRaw = """{"v":1,"id":"m2","seq":10,"corr_id":"c2","ts":"t","device_id":"gw","type":"ask","payload":{"text":"Ready for dinner?","title":"Kitchen"}}"""
        val askEvent = GatewayEnvelopeCodec.parseInboundEvent(GatewayEnvelopeCodec.decode(askRaw)!!) as GatewayInboundEvent.Announce
        assertEquals("Ready for dinner?", askEvent.text)
        assertTrue(askEvent.openMicForReply)
    }

    @Test
    fun webSocketAuthenticatesStreamsTurnAndDispatchesInboundPush() = runBlocking {
        val sawHello = CompletableDeferred<String>()
        val sawAuthHeader = CompletableDeferred<String?>()
        val inboundPush = CompletableDeferred<GatewayInboundEvent>()

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    sawAuthHeader.complete(response.request.header("Authorization"))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val env = GatewayEnvelopeCodec.decode(text) ?: return
                    when (env.type) {
                        "hello" -> {
                            sawHello.complete(text)
                            webSocket.send("""{"v":1,"id":"a1","seq":1,"corr_id":"${env.corrId}","ts":"t","device_id":"gw","type":"auth.ok","payload":{}}""")
                            webSocket.send("""{"v":1,"id":"w1","seq":2,"corr_id":"c-push","ts":"t","device_id":"gw","type":"announce","payload":{"text":"Doorbell rang"}}""")
                        }
                        "transcript" -> {
                            webSocket.send("""{"v":1,"id":"r1","seq":3,"corr_id":"${env.corrId}","ts":"t","device_id":"gw","type":"response.text","payload":{"delta":"All ","done":false}}""")
                            webSocket.send("""{"v":1,"id":"r2","seq":4,"corr_id":"${env.corrId}","ts":"t","device_id":"gw","type":"response.text","payload":{"delta":"clear.","done":true}}""")
                        }
                    }
                }
            })
        )

        val vault = InMemorySecretVault(mapOf(SecretKeys.GATEWAY_TOKEN to "gw-secret-token-4321"))
        val connected = CompletableDeferred<Unit>()
        val client = OpenBotGatewayClient(
            baseHttpClient = OkHttpClient(),
            secretVault = vault,
            deviceIdProvider = { "test-orbit" },
            onInboundEvent = { inboundPush.complete(it) }
        )
        client.setStateChangeListener { st, _ ->
            if (st == GatewayLinkState.CONNECTED) connected.complete(Unit)
        }

        val wsUrl = server.url("/ws/satellite").toString().replaceFirst("http", "ws")
        client.connect(GatewayConnectionConfig(wsUrl, BackendProtocol.OPENBOT_GATEWAY))

        withTimeout(5_000L) {
            connected.await()
            assertTrue(sawHello.await().contains("\"type\":\"hello\""))
            assertEquals("Bearer gw-secret-token-4321", sawAuthHeader.await())
            val event = inboundPush.await() as GatewayInboundEvent.Announce
            assertEquals("Doorbell rang", event.text)

            val chunks = mutableListOf<String>()
            val reply = client.streamUtterance("Status?", "sess-1", AgentDeltaConsumer { d, _ -> chunks.add(d) })
            assertEquals("All clear.", reply)
            assertEquals(listOf("All ", "clear."), chunks)
        }
        client.disconnect()
        client.release()
    }
}
