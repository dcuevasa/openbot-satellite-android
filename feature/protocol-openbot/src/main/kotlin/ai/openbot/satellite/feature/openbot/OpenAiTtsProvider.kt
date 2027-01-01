package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.BackendProtocol
import ai.openbot.satellite.core.contracts.TtsProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * OpenAI-compatible `POST /v1/audio/speech` TTS provider returning decoded PCM16 clips.
 */
class OpenAiTtsProvider(
    private val httpClient: OkHttpClient,
    private val endpointUrlProvider: () -> String,
    private val modelProvider: () -> String,
    private val defaultVoiceProvider: () -> String,
    private val apiKeyProvider: () -> String?,
    private val knownSecretsProvider: () -> Collection<String> = { emptyList() }
) : TtsProvider {

    override val providerId: String = "openai_compatible_tts"
    override val protocol: BackendProtocol = BackendProtocol.OPENAI_COMPATIBLE

    override suspend fun synthesizePcm(text: String, voiceId: String?): ByteArray =
        synthesizeClip(text, voiceId).pcm16Le

    suspend fun synthesizeClip(text: String, voiceId: String? = null): DecodedPcmClip =
        withContext(Dispatchers.IO) {
            val endpoint = endpointUrlProvider().trim()
            if (endpoint.isEmpty()) {
                throw IOException("TTS endpoint URL is not configured.")
            }
            val payload = buildJsonObject {
                put("model", modelProvider().ifBlank { HubBackendSettings.DEFAULT_TTS_MODEL })
                put("input", text)
                put("voice", voiceId?.ifBlank { null } ?: defaultVoiceProvider().ifBlank { HubBackendSettings.DEFAULT_TTS_VOICE })
                put("response_format", "wav")
            }

            val requestBuilder = Request.Builder()
                .url(endpoint)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            apiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() }?.let { key ->
                requestBuilder.header("Authorization", "Bearer $key")
            }

            try {
                httpClient.forEndpoint(endpoint).newCall(requestBuilder.build()).execute().use { response ->
                    val contentType = response.header("Content-Type")
                    val bytes = response.body?.bytes() ?: ByteArray(0)
                    if (!response.isSuccessful) {
                        val safeErr = CredentialRedactor.redact(
                            String(bytes.take(240).toByteArray(), Charsets.UTF_8),
                            knownSecretsProvider()
                        )
                        throw IOException("TTS HTTP ${response.code}: $safeErr")
                    }
                    PcmWavCodec.decodeWavOrPcm(bytes, contentType = contentType)
                }
            } catch (err: IOException) {
                throw IOException(CredentialRedactor.redact(err.message ?: "TTS request failed", knownSecretsProvider()), err)
            }
        }
}
