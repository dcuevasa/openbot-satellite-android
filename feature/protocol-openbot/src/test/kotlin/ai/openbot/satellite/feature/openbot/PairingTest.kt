package ai.openbot.satellite.feature.openbot

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.time.Instant

class PairingTest {
    private val now = Instant.parse("2027-01-01T00:00:00Z")
    private val gateway = """{"kind":"gateway","url":"wss://orbit.example.ts.net/ws/satellite"}"""

    private fun json(endpoints: String = gateway, extra: String = "", version: String = "1") =
        """{"format":"openbot.orbit.pair","version":$version$extra,"endpoints":[$endpoints]}"""

    private fun parse(text: String) = PairingConfigParser.parse(text.toByteArray(), now = now)

    private fun errorOf(text: String) = (parse(text) as PairingResult.Rejected).error

    @Test
    fun acceptsVersion1AndKeepsPathAndQuery() {
        val api = """{"kind":"api","url":"HTTPS://orbit.example.ts.net/base?v=2"}"""
        val config = (parse(json("$gateway,$api", ""","name":"Home","expiresAt":"2027-01-02T00:00:00Z"""")) as PairingResult.Valid).config
        assertEquals("wss://orbit.example.ts.net/ws/satellite", config.gatewayUrl)
        assertEquals("https://orbit.example.ts.net/base?v=2", config.apiUrl)
        assertFalse(config.cleartext)
        assertFalse(config.toString(), "example" in config.toString())
    }

    @Test
    fun rejectsEachInvalidPayloadWithItsError() {
        val invalid = listOf(
            "not json", "[]", "{}", json().replace("openbot.orbit.pair", "other"), json(version = "\"1\""),
            json(endpoints = ""), json(endpoints = "$gateway,$gateway"), json(endpoints = "$gateway,$gateway,$gateway"),
            json(endpoints = """{"kind":"api","url":"https://a.example"}"""),
            json(extra = ""","expiresAt":"tomorrow""""), json(extra = ""","expiresAt":"2027-02-01T00:00:00+01:00""""),
            json(extra = ""","token":"abc""""),
            json(endpoints = """{"kind":"gateway","url":"wss://a.example","Authorization":"x"}"""),
            json(extra = ""","x":${"[".repeat(5_000)}""")
        )
        invalid.forEach { assertEquals(it.take(120), PairingError.INVALID, errorOf(it)) }
        assertEquals(PairingError.UNSUPPORTED_VERSION, errorOf(json(version = "2")))
        assertEquals(PairingError.EXPIRED, errorOf(json(extra = ""","expiresAt":"2027-01-01T00:00:00Z"""")))
        assertEquals(PairingError.UNSUPPORTED_KIND, errorOf(json("""{"kind":"mqtt","url":"wss://a.example"}""")))
        listOf(
            "https://a.example", "ws://user:pw@a.example", "wss://a.example/#x", "wss://", "wss:///path",
            "wss://a.example/a b", "wss://a.example/?token=1", "ftp://a.example"
        ).forEach { url ->
            assertEquals(url, PairingError.INVALID_URL, errorOf(json("""{"kind":"gateway","url":"$url"}""")))
        }
    }

    @Test
    fun enforcesSizeAndUtf8Limits() {
        val big = json(extra = ""","name":"${"a".repeat(PairingConfigParser.MAX_QR_BYTES)}"""")
        assertTrue(parse(big) is PairingResult.Valid)
        assertTrue(PairingConfigParser.parse(big.toByteArray(), PairingConfigParser.MAX_QR_BYTES, now) is PairingResult.Rejected)
        assertTrue(PairingConfigParser.parse(byteArrayOf(0x7B, 0xC3.toByte(), 0x28, 0x7D), now = now) is PairingResult.Rejected)
    }

    @Test
    fun cleartextMustResolveOnlyToLocalAddresses() {
        val config = PairingConfig(null, "ws://gateway.home/ws", null)
        fun check(vararg ips: String) = PairingConfigParser.cleartextError(config) { ips.map(InetAddress::getByName) }
        assertNull(check("192.168.1.4"))
        assertEquals(PairingError.CLEARTEXT, check("8.8.8.8"))
        assertEquals(PairingError.CLEARTEXT, check("192.168.1.4", "8.8.8.8"))
        assertEquals(PairingError.CLEARTEXT, check())
        assertNull(PairingConfigParser.cleartextError(PairingConfig(null, "wss://a.example", null)) { error("no lookup") })
    }

    @Test
    fun tokensAreTrimmedAndHeaderSafe() {
        assertEquals("abc.DEF-1", PairingStore.cleanToken("  abc.DEF-1\n"))
        listOf("", "   ", "a b", "a\nb", "t\u00e9", "x".repeat(5_000)).forEach { assertNull(it, PairingStore.cleanToken(it)) }
    }

    @Test
    fun savingPutsTheTokenOnlyInTheVaultAndDropsKeysForAnotherApiHost() {
        val vault = InMemorySecretVault(mapOf(SecretKeys.OPENAI_API_KEY to "cloud-key"))
        val config = PairingConfig(null, "wss://gw.example/ws", "https://other.example")
        val settings = PairingStore.save(config, "tok", "https://api.openai.com/v1", vault)
        assertEquals("tok", vault.getSecret(SecretKeys.GATEWAY_TOKEN))
        assertNull("old key must not reach the new host", vault.getSecret(SecretKeys.OPENAI_API_KEY))
        assertFalse(settings.values.any { it == "tok" })

        val sameHost = PairingConfig(null, "wss://gw.example/ws", "https://gw.example")
        PairingStore.save(sameHost, "tok2", "", vault)
        assertEquals("tok2", vault.getSecret(SecretKeys.OPENAI_API_KEY))
        PairingStore.forget("tok2", vault)
        assertNull(vault.getSecret(SecretKeys.GATEWAY_TOKEN))
        assertNull(vault.getSecret(SecretKeys.OPENAI_API_KEY))
    }

    @Test
    fun probeReportsOnlyARealUpgradeAsConnected() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val url = "ws://127.0.0.1:${server.port}/ws"
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onOpen(webSocket: WebSocket, response: Response) = Unit
            }))
            assertEquals(PairingProbeResult.CONNECTED, PairingProbe.probe(OkHttpClient(), url, "t"))
            assertEquals("Bearer t", server.takeRequest().getHeader("Authorization"))
            server.enqueue(MockResponse().setResponseCode(401))
            assertEquals(PairingProbeResult.TOKEN_REJECTED, PairingProbe.probe(OkHttpClient(), url, "t"))
            server.enqueue(MockResponse().setResponseCode(200))
            assertEquals(PairingProbeResult.UNREACHABLE, PairingProbe.probe(OkHttpClient(), url, "t"))
        }
        assertEquals(PairingProbeResult.UNREACHABLE, PairingProbe.probe(OkHttpClient(), "ws://192.0.2.1/ws", "t"))
    }
}
