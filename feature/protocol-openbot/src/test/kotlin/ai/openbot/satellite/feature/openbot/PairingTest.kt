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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class PairingTest {
    private val now = Instant.parse("2027-01-01T00:00:00Z")
    private val gateway = """{"kind":"gateway","url":"wss://assistant.example.ts.net/ws/satellite"}"""

    private fun json(endpoints: String = gateway, extra: String = "", version: String = "1") =
        """{"format":"reboot.assistant.pair","version":$version$extra,"endpoints":[$endpoints]}"""

    private fun parse(text: String) = PairingConfigParser.parse(text.toByteArray(), now = now)

    private fun errorOf(text: String) = (parse(text) as PairingResult.Rejected).error

    @Test
    fun acceptsVersion1AndStoresCanonicalUrls() {
        val api = """{"kind":"api","url":"HTTPS://Assistant.Example.ts.net:443/base"}"""
        val config = (parse(json("$gateway,$api", ""","name":"Home","expiresAt":"2027-01-02T00:00:00Z"""")) as PairingResult.Valid).config
        assertEquals("wss://assistant.example.ts.net/ws/satellite", config.gatewayUrl)
        assertEquals("https://assistant.example.ts.net/base", config.apiUrl)
        assertEquals("2027-01-02T00:00:00Z", config.expiresAt.toString())
        assertFalse(config.cleartext)
        assertFalse(config.toString(), "example" in config.toString())
    }

    @Test
    fun rejectsEachInvalidPayloadWithItsError() {
        val invalid = listOf(
            "not json", "[]", "{}", json().replace("reboot.assistant.pair", "other"), json(version = "\"1\""),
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
        val big = json() + " ".repeat(PairingConfigParser.MAX_QR_BYTES)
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
    fun rejectsDuplicateUnknownHiddenAndOverlongFields() {
        val invalid = listOf(
            json(extra = ""","version":1"""),
            json(extra = ""","\u0076ersion":1"""),
            json("""{"kind":"gateway","url":"wss://a.example","url":"wss://b.example"}"""),
            json(extra = ""","@type":"x""""),
            json("""{"kind":"gateway","url":"wss://a.example","headers":{}}"""),
            json(extra = ""","meta":{"deep":{"API_KEY":"x"}}"""),
            json(extra = ""","name":"a\r\nb""""),
            json(extra = ""","name":"safe\u202Egpj.exe""""),
            json(extra = ""","name":"${"n".repeat(129)}"""")
        )
        invalid.forEach { assertEquals(it.take(120), PairingError.INVALID, errorOf(it)) }
        listOf("wss://a.example/?room=1", "wss://a.example:70000", "wss://a.example/" + "p".repeat(2_048)).forEach {
            assertEquals(it.take(60), PairingError.INVALID_URL, errorOf(json("""{"kind":"gateway","url":"$it"}""")))
        }
        assertTrue(parse(json(extra = ""","name":"${"n".repeat(128)}"""")) is PairingResult.Valid)
    }

    @Test
    fun internationalHostsAreStoredAsPunycode() {
        val config = (parse(json("""{"kind":"gateway","url":"wss://b\u00fccher.example/ws"}""")) as PairingResult.Valid).config
        assertEquals("wss://xn--bcher-kva.example/ws", config.gatewayUrl)
        assertEquals("wss://xn--bcher-kva.example", PairingConfigParser.origin(config.gatewayUrl))
        assertEquals("ws://[::1]:8765", PairingConfigParser.origin("ws://[::1]:8765/ws"))
    }

    @Test
    fun readingStopsOneBytePastTheCap() {
        var served = 0
        val endless = object : java.io.InputStream() {
            override fun read(): Int = 'a'.code.also { served++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int = len.also { served += it; b.fill(97, off, off + it) }
        }
        val bytes = PairingConfigParser.readCapped(endless, 1_000)
        assertEquals(1_001, bytes.size)
        assertEquals(1_001, served)
        assertTrue(PairingConfigParser.parse(bytes, 1_000, now) is PairingResult.Rejected)
    }

    @Test
    fun aRebindingHostNameIsRefusedAtConnectTime() {
        var answer = "192.168.1.4"
        val dns = LocalOnlyDns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByName(answer))
        })
        assertEquals(1, dns.lookup("gw.home").size)
        answer = "8.8.8.8"
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { dns.lookup("gw.home") }
        val mapped = PairingConfig(null, "ws://[::ffff:8.8.8.8]/ws", null)
        assertEquals(PairingError.CLEARTEXT, PairingConfigParser.cleartextError(mapped))
    }

    private val config = PairingConfig(null, "wss://gw.example/ws", "https://api.example/")

    private fun commit(result: PairingProbeResult, vault: SecretVault) =
        PairingStore.commit(config, result, "tok", "https://api.openai.com/v1", vault)

    @Test
    fun onlyAnAcceptedTokenIsStoredAndNeverCopied() {
        val vault = InMemorySecretVault(mapOf(SecretKeys.OPENAI_API_KEY to "cloud-key"))
        val settings = commit(PairingProbeResult.CONNECTED, vault)!!
        assertEquals("tok", vault.getSecret(SecretKeys.GATEWAY_TOKEN))
        assertNull("old key must not reach the new origin", vault.getSecret(SecretKeys.OPENAI_API_KEY))
        assertFalse(settings.values.any { it == "tok" })

        val offline = InMemorySecretVault()
        assertNull(commit(PairingProbeResult.UNREACHABLE, offline))
        assertTrue(offline.allKnownValues().isEmpty())
    }

    @Test
    fun successfulReplacementCommitsTheCandidateAfterAuthentication() {
        val moved = InMemorySecretVault(
            mapOf(SecretKeys.GATEWAY_TOKEN to "old", SecretKeys.OPENAI_API_KEY to "old")
        )
        val settings = PairingStore.commit(
            config, PairingProbeResult.CONNECTED, "new", "https://old-api.example/v1", moved
        )
        assertTrue(settings != null)
        assertEquals("new", moved.getSecret(SecretKeys.GATEWAY_TOKEN))
        assertNull(moved.getSecret(SecretKeys.OPENAI_API_KEY))
    }

    @Test
    fun unsuccessfulProbesPreserveTheExistingPairingAndSecrets() {
        val vault = InMemorySecretVault(
            mapOf(
                SecretKeys.GATEWAY_TOKEN to "working-token",
                SecretKeys.OPENAI_API_KEY to "working-api-key"
            )
        )
        val rejected = PairingStore.commit(
            config, PairingProbeResult.TOKEN_REJECTED, "candidate-token",
            "https://old-api.example/v1", vault
        )
        assertNull(rejected)
        assertEquals("working-token", vault.getSecret(SecretKeys.GATEWAY_TOKEN))
        assertEquals("working-api-key", vault.getSecret(SecretKeys.OPENAI_API_KEY))

        val offline = PairingStore.commit(
            config, PairingProbeResult.UNREACHABLE, "candidate-token",
            "https://old-api.example/v1", vault
        )
        assertNull(offline)
        assertEquals("working-token", vault.getSecret(SecretKeys.GATEWAY_TOKEN))
        assertEquals("working-api-key", vault.getSecret(SecretKeys.OPENAI_API_KEY))
    }

    @Test
    fun expiredReviewCannotCommitEvenAfterAnEarlierParse() {
        val expired = config.copy(expiresAt = Instant.parse("2000-01-01T00:00:00Z"))
        val vault = InMemorySecretVault()
        val settings = PairingStore.commit(
            expired, PairingProbeResult.CONNECTED, "candidate-token", "", vault
        )
        assertNull(settings)
        assertTrue(vault.allKnownValues().isEmpty())
    }

    @Test
    fun configThatExpiresWhileUnderReviewCannotCommit() {
        val reviewed = (parse(json(extra = ""","expiresAt":"2027-01-01T00:01:00Z"""")) as PairingResult.Valid).config
        assertFalse(reviewed.isExpired(now))

        val vault = InMemorySecretVault()
        val settings = PairingStore.commit(
            reviewed,
            PairingProbeResult.CONNECTED,
            "candidate-token",
            "",
            vault,
            clock = { Instant.parse("2027-01-01T00:02:00Z") }
        )

        assertNull(settings)
        assertTrue(vault.allKnownValues().isEmpty())
    }

    @Test
    fun expiryCrossingDuringVaultReadsPreventsSecretCommit() {
        val reviewed = config.copy(expiresAt = Instant.parse("2027-01-01T00:01:00Z"))
        var clockCalls = 0
        val vault = InMemorySecretVault(mapOf(SecretKeys.GATEWAY_TOKEN to "working-token"))

        val settings = PairingStore.commit(
            reviewed,
            PairingProbeResult.CONNECTED,
            "candidate-token",
            "",
            vault,
            clock = {
                clockCalls++
                if (clockCalls == 1) Instant.parse("2027-01-01T00:00:59Z")
                else Instant.parse("2027-01-01T00:01:00Z")
            }
        )

        assertNull(settings)
        assertEquals(2, clockCalls)
        assertEquals("working-token", vault.getSecret(SecretKeys.GATEWAY_TOKEN))
    }

    @Test
    fun expiryWhileWaitingForVaultLockPreventsSecretCommit() {
        val reviewed = config.copy(expiresAt = Instant.parse("2027-01-01T00:01:00Z"))
        val vault = InMemorySecretVault(mapOf(SecretKeys.GATEWAY_TOKEN to "working-token"))
        val firstExpiryCheck = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val currentTime = AtomicReference(Instant.parse("2027-01-01T00:00:59Z"))
        val result = AtomicReference<Map<String, String>?>(null)

        synchronized(vault) {
            Thread {
                result.set(
                    PairingStore.commit(
                        reviewed,
                        PairingProbeResult.CONNECTED,
                        "candidate-token",
                        "",
                        vault,
                        clock = {
                            firstExpiryCheck.countDown()
                            currentTime.get()
                        }
                    )
                )
                finished.countDown()
            }.start()

            assertTrue(firstExpiryCheck.await(2, TimeUnit.SECONDS))
            currentTime.set(Instant.parse("2027-01-01T00:01:00Z"))
        }

        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertNull(result.get())
        assertEquals("working-token", vault.getSecret(SecretKeys.GATEWAY_TOKEN))
    }

    @Test
    fun rejectedSameTokenFromAnotherGatewayDoesNotForgetWorkingCredentials() {
        val vault = InMemorySecretVault(
            mapOf(
                SecretKeys.GATEWAY_TOKEN to "shared-token",
                SecretKeys.OPENAI_API_KEY to "shared-token"
            )
        )

        PairingStore.forgetRejectedGatewayToken(
            "shared-token", "wss://candidate.example/ws", "wss://working.example/ws", vault
        )

        assertEquals("shared-token", vault.getSecret(SecretKeys.GATEWAY_TOKEN))
        assertEquals("shared-token", vault.getSecret(SecretKeys.OPENAI_API_KEY))
    }

    @Test
    fun rejectedSameTokenFromSameGatewayRemovesGatewayAndLegacyCopies() {
        val vault = InMemorySecretVault(
            mapOf(
                SecretKeys.GATEWAY_TOKEN to "shared-token",
                SecretKeys.OPENAI_API_KEY to "shared-token"
            )
        )

        PairingStore.forgetRejectedGatewayToken(
            "shared-token", "wss://gw.example/new-path", "wss://gw.example/old-path", vault
        )

        assertNull(vault.getSecret(SecretKeys.GATEWAY_TOKEN))
        assertNull(vault.getSecret(SecretKeys.OPENAI_API_KEY))
    }

    @Test
    fun addingAnApiOriginToPreviouslyBlankSettingsClearsUnboundKeys() {
        val vault = InMemorySecretVault(
            mapOf(
                SecretKeys.OPENAI_API_KEY to "openai-key",
                SecretKeys.STT_API_KEY to "stt-key",
                SecretKeys.LLM_API_KEY to "llm-key",
                SecretKeys.TTS_API_KEY to "tts-key"
            )
        )

        assertTrue(PairingStore.commit(config, PairingProbeResult.CONNECTED, "gateway-token", "", vault) != null)

        listOf(
            SecretKeys.OPENAI_API_KEY,
            SecretKeys.STT_API_KEY,
            SecretKeys.LLM_API_KEY,
            SecretKeys.TTS_API_KEY
        ).forEach { assertNull(it, vault.getSecret(it)) }
    }

    @Test
    fun invalidPriorApiOriginIsTreatedAsAReplacement() {
        assertTrue(PairingStore.replacesApiOrigin("not a URL", config))
    }

    @Test
    fun typedApiUrlEditClearsCredentialsBeforeRebindingFromUnsetOrInvalidOrigin() {
        listOf("", "not a URL").forEach { previousUrl ->
            val settings = mutableMapOf(HubSettingKeys.OPENAI_BASE_URL to previousUrl)
            val nextUrl = "https://new-api.example/v1"
            val vault = InMemorySecretVault(
                mapOf(
                    SecretKeys.OPENAI_API_KEY to "openai-key",
                    SecretKeys.STT_API_KEY to "stt-key",
                    SecretKeys.LLM_API_KEY to "llm-key",
                    SecretKeys.TTS_API_KEY to "tts-key"
                )
            )

            assertTrue(
                PairingStore.clearApiCredentialsForOriginChange(
                    HubSettingKeys.OPENAI_BASE_URL,
                    settings[HubSettingKeys.OPENAI_BASE_URL].orEmpty(),
                    nextUrl,
                    vault
                )
            )
            settings[HubSettingKeys.OPENAI_BASE_URL] = nextUrl
            assertEquals(nextUrl, settings[HubSettingKeys.OPENAI_BASE_URL])
            listOf(
                SecretKeys.OPENAI_API_KEY,
                SecretKeys.STT_API_KEY,
                SecretKeys.LLM_API_KEY,
                SecretKeys.TTS_API_KEY
            ).forEach { assertNull(it, vault.getSecret(it)) }
        }
    }

    @Test
    fun editingAStageOriginClearsOnlyItsKeyAndTheSharedFallback() {
        val vault = InMemorySecretVault(
            mapOf(
                SecretKeys.OPENAI_API_KEY to "shared-key",
                SecretKeys.STT_API_KEY to "stt-key",
                SecretKeys.LLM_API_KEY to "llm-key",
                SecretKeys.TTS_API_KEY to "tts-key"
            )
        )

        PairingStore.forgetApiCredentialsForEndpoint(HubSettingKeys.STT_BASE_URL_OVERRIDE, vault)

        assertNull(vault.getSecret(SecretKeys.OPENAI_API_KEY))
        assertNull(vault.getSecret(SecretKeys.STT_API_KEY))
        assertEquals("llm-key", vault.getSecret(SecretKeys.LLM_API_KEY))
        assertEquals("tts-key", vault.getSecret(SecretKeys.TTS_API_KEY))
    }

    @Test
    fun forgettingGatewayTokenAlsoRemovesLegacyCopiesButKeepsIndependentKeys() {
        val vault = InMemorySecretVault(
            mapOf(
                SecretKeys.GATEWAY_TOKEN to "legacy-copy",
                SecretKeys.OPENAI_API_KEY to "legacy-copy",
                SecretKeys.TTS_API_KEY to "independent-api-key"
            )
        )
        PairingStore.forgetGatewayCredentials(vault)
        assertNull(vault.getSecret(SecretKeys.GATEWAY_TOKEN))
        assertNull(vault.getSecret(SecretKeys.OPENAI_API_KEY))
        assertEquals("independent-api-key", vault.getSecret(SecretKeys.TTS_API_KEY))
    }

    @Test
    fun gatewayTokenIsNeverUsedAsAnApiKeyFallback() {
        val vault = InMemorySecretVault(mapOf(SecretKeys.GATEWAY_TOKEN to "gateway-bearer"))
        assertNull(StageEndpointResolver.resolveApiKey(vault, null))
        assertNull(StageEndpointResolver.resolveApiKey(vault, SecretKeys.OPENAI_API_KEY))
    }

    /** A Gateway that answers `hello` with [reply], or closes with [closeCode]. */
    private fun gateway(reply: String?, closeCode: Int = 0) = MockResponse().withWebSocketUpgrade(
        object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                assertTrue(text, "\"hello\"" in text)
                if (reply != null) webSocket.send("""{"type":"$reply"}""")
                if (closeCode != 0) webSocket.close(closeCode, "no")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }
    )

    @Test
    fun onlyAnAuthOkRoundTripCountsAsConnected() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val url = "ws://127.0.0.1:${server.port}/ws"
            suspend fun probe() = PairingProbe.probe(OkHttpClient(), url, "t", 1_500L)
            server.enqueue(gateway("auth.ok"))
            assertEquals(PairingProbeResult.CONNECTED, probe())
            assertEquals("Bearer t", server.takeRequest().getHeader("Authorization"))
            server.enqueue(MockResponse().setResponseCode(401))
            assertEquals(PairingProbeResult.TOKEN_REJECTED, probe())
            server.enqueue(gateway("auth.error"))
            assertEquals(PairingProbeResult.TOKEN_REJECTED, probe())
            server.enqueue(gateway(null, closeCode = 4001))
            assertEquals(PairingProbeResult.TOKEN_REJECTED, probe())
            server.enqueue(gateway(null))
            assertEquals("an open socket alone proves nothing", PairingProbeResult.UNREACHABLE, probe())
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://192.0.2.1/ws"))
            assertEquals(PairingProbeResult.UNREACHABLE, probe())
        }
        assertEquals(PairingProbeResult.UNREACHABLE, PairingProbe.probe(OkHttpClient(), "ws://192.0.2.1/ws", "t"))
    }

    @Test
    fun expiryCrossingAfterReviewPreventsProbeFromStarting() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val reviewed = PairingConfig(
                null,
                "ws://127.0.0.1:${server.port}/ws",
                null,
                Instant.parse("2027-01-01T00:01:00Z")
            )

            val result = PairingProbe.probe(
                OkHttpClient(),
                reviewed,
                "candidate-token",
                timeoutMs = 1_000L,
                clock = { Instant.parse("2027-01-01T00:02:00Z") }
            )

            assertNull(result)
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun aCrossOriginRedirectNeverCarriesTheBearerToken() {
        MockWebServer().use { first ->
            MockWebServer().use { second ->
                first.start()
                second.start()
                first.enqueue(MockResponse().setResponseCode(307).setHeader("Location", second.url("/b").toString()))
                second.enqueue(MockResponse().setBody("ok"))
                val url = first.url("/a").toString()
                val request = okhttp3.Request.Builder().url(url).header("Authorization", "Bearer t").build()
                OkHttpClient().forEndpoint(url).newCall(request).execute().close()
                assertNull(second.takeRequest().getHeader("Authorization"))
            }
        }
    }
}
