package ai.openbot.satellite.feature.openbot

import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

data class ConnectionTestReport(
    val overallOk: Boolean,
    val summary: String,
    val details: List<String>
)

/**
 * Non-blocking connectivity probe for configured OpenBot Gateway WebSocket and
 * OpenAI-compatible HTTP endpoints. All diagnostic output is scrubbed via [CredentialRedactor].
 */
class HubConnectionTester(
    private val httpClient: OkHttpClient
) {
    suspend fun testConnection(
        settings: HubBackendSettings,
        secrets: SecretVault
    ): ConnectionTestReport = withContext(Dispatchers.IO) {
        val known = secrets.allKnownValues()
        val details = mutableListOf<String>()
        var anyCheckRun = false
        var allOk = true

        val gatewayUrl = settings.gatewayWsUrl.trim()
        if (gatewayUrl.isNotEmpty() && (settings.backendMode == HubBackendMode.OPENBOT_GATEWAY || settings.perStageOverridesEnabled)) {
            anyCheckRun = true
            val (ok, msg) = probeGatewayWebSocket(gatewayUrl, secrets.getSecret(SecretKeys.GATEWAY_TOKEN), known)
            details.add(msg)
            if (!ok) allOk = false
        }

        val openAiBase = settings.openAiBaseUrl.trim()
        if (openAiBase.isNotEmpty() && (settings.backendMode == HubBackendMode.OPENAI_COMPATIBLE || settings.perStageOverridesEnabled || gatewayUrl.isEmpty())) {
            anyCheckRun = true
            val (ok, msg) = probeOpenAiModels(
                baseUrl = openAiBase,
                apiKey = StageEndpointResolver.resolveApiKey(secrets, null),
                label = "OpenAI API",
                knownSecrets = known
            )
            details.add(msg)
            if (!ok) allOk = false
        }

        if (!anyCheckRun) {
            return@withContext ConnectionTestReport(
                overallOk = false,
                summary = "No remote endpoint configured (Offline Local mode).",
                details = listOf("Set a Gateway WSS URL or OpenAI-compatible Base URL first.")
            )
        }

        val summary = if (allOk) "Connection verified (${details.size} check${if (details.size == 1) "" else "s"} OK)" else "Connection check failed"
        ConnectionTestReport(overallOk = allOk, summary = summary, details = details)
    }

    private suspend fun probeGatewayWebSocket(
        wsUrl: String,
        token: String?,
        knownSecrets: Collection<String>
    ): Pair<Boolean, String> {
        val started = SystemClock.elapsedRealtime()
        val client = httpClient.forEndpoint(wsUrl).newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        val reqBuilder = Request.Builder().url(wsUrl)
        token?.trim()?.takeIf { it.isNotEmpty() }?.let { reqBuilder.header("Authorization", "Bearer $it") }

        val result = CompletableDeferred<Pair<Boolean, String>>()
        val ws = runCatching {
            client.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val elapsed = SystemClock.elapsedRealtime() - started
                    webSocket.close(1000, "probe_ok")
                    result.complete(true to "Gateway WS: OK (${elapsed}ms)")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val codePart = response?.code?.let { "HTTP $it " }.orEmpty()
                    val safeMsg = CredentialRedactor.redact(t.message ?: "handshake failed", knownSecrets)
                    result.complete(false to "Gateway WS: FAIL ($codePart$safeMsg)")
                }
            })
        }.getOrElse { err ->
            return false to "Gateway WS: FAIL (${CredentialRedactor.redact(err.message, knownSecrets)})"
        }

        return withTimeoutOrNull(6_000L) { result.await() } ?: run {
            ws.cancel()
            false to "Gateway WS: TIMEOUT (>6s)"
        }
    }

    private fun probeOpenAiModels(
        baseUrl: String,
        apiKey: String?,
        label: String,
        knownSecrets: Collection<String>
    ): Pair<Boolean, String> {
        val url = StageEndpointResolver.resolveOpenAiEndpoint(baseUrl, "models")
        val started = SystemClock.elapsedRealtime()
        val client = httpClient.forEndpoint(url).newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        val reqBuilder = Request.Builder().url(url).get()
        apiKey?.trim()?.takeIf { it.isNotEmpty() }?.let { reqBuilder.header("Authorization", "Bearer $it") }

        return runCatching {
            client.newCall(reqBuilder.build()).execute().use { response ->
                val elapsed = SystemClock.elapsedRealtime() - started
                if (response.isSuccessful) {
                    true to "$label: OK HTTP ${response.code} (${elapsed}ms)"
                } else {
                    false to "$label: FAIL HTTP ${response.code} (${elapsed}ms)"
                }
            }
        }.getOrElse { err ->
            false to "$label: FAIL (${CredentialRedactor.redact(err.message, knownSecrets)})"
        }
    }
}
