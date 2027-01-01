package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.BackendProtocol
import ai.openbot.satellite.core.contracts.SttProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * OpenAI-compatible `POST /v1/audio/transcriptions` STT adapter.
 * Accepts either raw 16 kHz PCM16 LE mono bytes or an already-encoded WAV clip.
 */
class OpenAiSttProvider(
    private val httpClient: OkHttpClient,
    private val endpointUrlProvider: () -> String,
    private val modelProvider: () -> String,
    private val apiKeyProvider: () -> String?,
    private val knownSecretsProvider: () -> Collection<String> = { emptyList() }
) : SttProvider {

    override val providerId: String = "openai_compatible_stt"
    override val protocol: BackendProtocol = BackendProtocol.OPENAI_COMPATIBLE

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun transcribe(pcm16kMono: ByteArray, languageTag: String?): String =
        withContext(Dispatchers.IO) {
            val endpoint = endpointUrlProvider().trim()
            if (endpoint.isEmpty()) {
                throw IOException("STT endpoint URL is not configured.")
            }
            val wavBytes = PcmWavCodec.encodePcm16LeBytesToWav(pcm16kMono, sampleRateHz = 16_000)
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    name = "file",
                    filename = "utterance.wav",
                    body = wavBytes.toRequestBody("audio/wav".toMediaType())
                )
                .addFormDataPart("model", modelProvider().ifBlank { HubBackendSettings.DEFAULT_STT_MODEL })
                .addFormDataPart("response_format", "json")
                .apply {
                    if (!languageTag.isNullOrBlank()) {
                        addFormDataPart("language", languageTag.trim())
                    }
                }
                .build()

            val requestBuilder = Request.Builder()
                .url(endpoint)
                .post(multipart)
            apiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() }?.let { key ->
                requestBuilder.header("Authorization", "Bearer $key")
            }

            try {
                httpClient.forEndpoint(endpoint).newCall(requestBuilder.build()).execute().use { response ->
                    val rawBody = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val safeBody = CredentialRedactor.redact(rawBody.take(240), knownSecretsProvider())
                        throw IOException("STT HTTP ${response.code}: $safeBody")
                    }
                    parseTranscript(rawBody)
                }
            } catch (err: IOException) {
                throw IOException(CredentialRedactor.redact(err.message ?: "STT request failed", knownSecretsProvider()), err)
            }
        }

    internal fun parseTranscript(rawBody: String): String {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return ""
        return runCatching {
            val obj = json.parseToJsonElement(trimmed).jsonObject
            obj["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        }.getOrElse { trimmed }
    }
}
