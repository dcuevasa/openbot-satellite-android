package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.AgentDeltaConsumer
import ai.openbot.satellite.core.contracts.BackendProtocol
import ai.openbot.satellite.core.contracts.StreamingConversationAgent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.IOException

/**
 * OpenAI-compatible `POST /v1/chat/completions` conversation agent supporting:
 * - Server-Sent Events (`text/event-stream`) incremental delta streaming
 * - Non-streaming `application/json` responses
 * - Automatic retry with `stream: false` when a server rejects streaming (HTTP 400/422/501)
 */
class OpenAiChatAgent(
    private val httpClient: OkHttpClient,
    private val endpointUrlProvider: () -> String,
    private val modelProvider: () -> String,
    private val systemPromptProvider: () -> String,
    private val apiKeyProvider: () -> String?,
    private val knownSecretsProvider: () -> Collection<String> = { emptyList() }
) : StreamingConversationAgent {

    override val agentId: String = "openai_compatible_chat"
    override val protocol: BackendProtocol = BackendProtocol.OPENAI_COMPATIBLE

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun handleUtterance(utterance: String, sessionId: String): String =
        streamUtterance(utterance, sessionId)

    override suspend fun streamUtterance(
        utterance: String,
        sessionId: String,
        onDelta: AgentDeltaConsumer
    ): String = withContext(Dispatchers.IO) {
        val endpoint = endpointUrlProvider().trim()
        if (endpoint.isEmpty()) {
            throw IOException("LLM endpoint URL is not configured.")
        }
        try {
            executeChat(endpoint, utterance, stream = true, onDelta = onDelta)
        } catch (err: StreamUnsupportedException) {
            executeChat(endpoint, utterance, stream = false, onDelta = onDelta)
        } catch (err: IOException) {
            throw IOException(CredentialRedactor.redact(err.message ?: "LLM request failed", knownSecretsProvider()), err)
        }
    }

    private fun executeChat(
        endpoint: String,
        utterance: String,
        stream: Boolean,
        onDelta: AgentDeltaConsumer
    ): String {
        val sysPrompt = systemPromptProvider().trim()
        val payload = buildJsonObject {
            put("model", modelProvider().ifBlank { HubBackendSettings.DEFAULT_LLM_MODEL })
            put("stream", stream)
            put("messages", buildJsonArray {
                if (sysPrompt.isNotEmpty()) {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", sysPrompt)
                    })
                }
                add(buildJsonObject {
                    put("role", "user")
                    put("content", utterance)
                })
            })
        }

        val requestBuilder = Request.Builder()
            .url(endpoint)
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Accept", if (stream) "text/event-stream, application/json" else "application/json")
        apiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() }?.let { key ->
            requestBuilder.header("Authorization", "Bearer $key")
        }

        httpClient.forEndpoint(endpoint).newCall(requestBuilder.build()).execute().use { response ->
            val contentType = response.header("Content-Type").orEmpty()
            if (!response.isSuccessful) {
                val errBody = response.body?.string().orEmpty()
                if (stream && response.code in setOf(400, 422, 501)) {
                    throw StreamUnsupportedException("HTTP ${response.code}")
                }
                val safeErr = CredentialRedactor.redact(errBody.take(240), knownSecretsProvider())
                throw IOException("LLM HTTP ${response.code}: $safeErr")
            }

            val body = response.body ?: return ""
            return if (contentType.contains("text/event-stream", ignoreCase = true)) {
                readSseStream(body.charStream().buffered(), onDelta)
            } else {
                val raw = body.string()
                val text = if (raw.trimStart().startsWith("data:")) {
                    readSseStream(raw.reader().buffered(), onDelta)
                } else {
                    val content = parseNonStreamingJson(raw)
                    if (content.isNotEmpty()) {
                        onDelta.onTextDelta(content, content)
                    }
                    content
                }
                text
            }
        }
    }

    private fun readSseStream(reader: BufferedReader, onDelta: AgentDeltaConsumer): String {
        val acc = StringBuilder()
        reader.use { br ->
            while (true) {
                val line = br.readLine() ?: break
                val trimmed = line.trim()
                if (!trimmed.startsWith("data:")) continue
                val data = trimmed.removePrefix("data:").trim()
                if (data == "[DONE]") break
                if (data.isEmpty()) continue
                val delta = extractSseDelta(data)
                if (!delta.isNullOrEmpty()) {
                    acc.append(delta)
                    onDelta.onTextDelta(delta, acc.toString())
                }
            }
        }
        return acc.toString().trim()
    }

    private fun extractSseDelta(rawJson: String): String? = runCatching {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val firstChoice = root["choices"]?.jsonArray?.firstOrNull() as? JsonObject ?: return null
        val deltaContent = (firstChoice["delta"] as? JsonObject)?.get("content")?.jsonPrimitive?.contentOrNull
        if (!deltaContent.isNullOrEmpty()) return deltaContent
        (firstChoice["message"] as? JsonObject)?.get("content")?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    private fun parseNonStreamingJson(rawJson: String): String = runCatching {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val firstChoice = root["choices"]?.jsonArray?.firstOrNull() as? JsonObject ?: return ""
        (firstChoice["message"] as? JsonObject)?.get("content")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    }.getOrDefault("")

    private class StreamUnsupportedException(message: String) : IOException(message)
}
