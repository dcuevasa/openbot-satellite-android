package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.AgentDeltaConsumer
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

class OpenAiAdaptersMockServerTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun sttUploadsMultipartWavAndParsesTranscript() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"text":"Turn on desk light"}""")
        )
        val stt = OpenAiSttProvider(
            httpClient = client,
            endpointUrlProvider = { server.url("/v1/audio/transcriptions").toString() },
            modelProvider = { "whisper-1" },
            apiKeyProvider = { "sk-test-1234567890" }
        )

        val pcm = ShortArray(1600) { i -> ((i % 40) * 100).toShort() }
        val wav = PcmWavCodec.encodePcm16MonoWav(pcm, sampleRateHz = 16_000)
        val text = stt.transcribe(wav, languageTag = "en")
        assertEquals("Turn on desk light", text)

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v1/audio/transcriptions", req.path)
        assertEquals("Bearer sk-test-1234567890", req.getHeader("Authorization"))
        val contentType = req.getHeader("Content-Type").orEmpty()
        assertTrue(contentType.startsWith("multipart/form-data"))
        val bodyBytes = req.body.readByteArray()
        val bodyLatin = String(bodyBytes, Charsets.ISO_8859_1)
        assertTrue(bodyLatin.contains("filename=\"utterance.wav\""))
        assertTrue(bodyLatin.contains("RIFF"))
        assertTrue(bodyLatin.contains("WAVE"))
        assertTrue(bodyLatin.contains("whisper-1"))
    }

    @Test
    fun sttRedactsSecretInHttpErrorMessage() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":"bad key sk-super-secret-token-9999"}""")
        )
        val stt = OpenAiSttProvider(
            httpClient = client,
            endpointUrlProvider = { server.url("/v1/audio/transcriptions").toString() },
            modelProvider = { "whisper-1" },
            apiKeyProvider = { "sk-super-secret-token-9999" },
            knownSecretsProvider = { listOf("sk-super-secret-token-9999") }
        )

        val failure = try {
            stt.transcribe(ByteArray(64))
            null
        } catch (err: IOException) {
            err
        }
        assertTrue(failure != null)
        assertFalse(failure!!.message!!.contains("sk-super-secret-token-9999"))
        assertTrue(failure.message!!.contains("[REDACTED]"))
    }

    @Test
    fun chatAgentStreamsSseDeltasProgressively() = runTest {
        val sse = buildString {
            append("data: {\"choices\":[{\"delta\":{\"content\":\"Hello \"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"content\":\"Orbit\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"content\":\"!\"}}]}\n\n")
            append("data: [DONE]\n\n")
        }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(sse)
        )
        val chat = OpenAiChatAgent(
            httpClient = client,
            endpointUrlProvider = { server.url("/v1/chat/completions").toString() },
            modelProvider = { "gpt-4o-mini" },
            systemPromptProvider = { "Be concise." },
            apiKeyProvider = { "sk-chat-key-123456" }
        )

        val deltas = mutableListOf<String>()
        val final = chat.streamUtterance("Hi", "s1", AgentDeltaConsumer { delta, _ -> deltas.add(delta) })
        assertEquals("Hello Orbit!", final)
        assertEquals(listOf("Hello ", "Orbit", "!"), deltas)

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v1/chat/completions", req.path)
        assertEquals("Bearer sk-chat-key-123456", req.getHeader("Authorization"))
        val reqBody = req.body.readUtf8()
        assertTrue(reqBody.contains("\"stream\":true"))
        assertTrue(reqBody.contains("Be concise."))
    }

    @Test
    fun chatAgentFallsBackToNonStreamingJsonAndRetriesOnHttp400() = runTest {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"stream unsupported"}"""))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"Non-stream reply."}}]}""")
        )
        val chat = OpenAiChatAgent(
            httpClient = client,
            endpointUrlProvider = { server.url("/v1/chat/completions").toString() },
            modelProvider = { "gpt-4o-mini" },
            systemPromptProvider = { "" },
            apiKeyProvider = { null }
        )

        val reply = chat.streamUtterance("Ping", "s2")
        assertEquals("Non-stream reply.", reply)

        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        assertTrue(req1.body.readUtf8().contains("\"stream\":true"))
        assertTrue(req2.body.readUtf8().contains("\"stream\":false"))
    }

    @Test
    fun ttsSynthesizesAndDecodesWavWithExtraMetadataChunks() = runTest {
        val samplePcm = shortArrayOf(100, -200, 300, -400)
        val standardWav = PcmWavCodec.encodePcm16MonoWav(samplePcm, sampleRateHz = 24_000)
        // Splice a dummy 6-byte LIST chunk between fmt and data chunks to confirm chunk-scanning parser.
        val beforeData = standardWav.copyOfRange(0, 36)
        val dataChunk = standardWav.copyOfRange(36, standardWav.size)
        val listChunk = byteArrayOf(
            'L'.code.toByte(), 'I'.code.toByte(), 'S'.code.toByte(), 'T'.code.toByte(),
            4, 0, 0, 0,
            'I'.code.toByte(), 'N'.code.toByte(), 'F'.code.toByte(), 'O'.code.toByte()
        )
        val wavWithList = beforeData + listChunk + dataChunk

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "audio/wav")
                .setBody(Buffer().write(wavWithList))
        )

        val tts = OpenAiTtsProvider(
            httpClient = client,
            endpointUrlProvider = { server.url("/v1/audio/speech").toString() },
            modelProvider = { "tts-1" },
            defaultVoiceProvider = { "alloy" },
            apiKeyProvider = { "sk-tts-123456" }
        )

        val clip = tts.synthesizeClip("Hello")
        assertEquals(24_000, clip.sampleRateHz)
        assertEquals(1, clip.channels)
        assertEquals(samplePcm.size * 2, clip.pcm16Le.size)

        val req = server.takeRequest()
        assertEquals("/v1/audio/speech", req.path)
        assertTrue(req.body.readUtf8().contains("\"response_format\":\"wav\""))
    }
}
