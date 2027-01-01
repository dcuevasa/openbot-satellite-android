package ai.openbot.satellite.feature.ha

import ai.openbot.satellite.core.contracts.HaAssistOutcome
import ai.openbot.satellite.core.contracts.HaEntityTileState
import ai.openbot.satellite.core.contracts.HaIntegrationLinkState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * Home Assistant WebSocket API client (`/api/websocket`):
 * - Long-lived access token authentication (read strictly from secret provider, never logged)
 * - Live entity state snapshot (`get_states`) + incremental `state_changed` subscription
 * - Quick-tap entity service calls (`call_service`)
 * - Tier-1 Assist fast path (`assist_pipeline/run`) with seamless escalation fallback
 * - Strictly inert (zero sockets, zero reconnect loops) until [connect] is called
 */
class HaWebSocketClient(
    private val baseHttpClient: OkHttpClient,
    private val accessTokenProvider: () -> String?,
    private val knownSecretsProvider: () -> Collection<String> = { emptyList() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onStateChanged: (HaIntegrationLinkState, String?) -> Unit = { _, _ -> },
    private val onEntitiesUpdated: (Map<String, HaEntityTileState>) -> Unit = {}
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val nextMsgId = AtomicInteger(1)
    private val connectedFlag = AtomicBoolean(false)
    private val authenticatedFlag = AtomicBoolean(false)
    private val manualDisconnect = AtomicBoolean(true)

    private val entities = ConcurrentHashMap<String, HaEntityTileState>()
    private val pendingAssistRuns = ConcurrentHashMap<Int, CompletableDeferred<HaAssistOutcome>>()

    @Volatile
    private var getStatesRequestId: Int = -1

    @Volatile
    private var activeWsUrl: String? = null

    @Volatile
    private var insecureLocal: Boolean = false

    @Volatile
    private var activeSocket: WebSocket? = null

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var backoffAttempt: Int = 0

    @Volatile
    private var linkState: HaIntegrationLinkState = HaIntegrationLinkState.DISABLED

    fun currentLinkState(): HaIntegrationLinkState = linkState

    fun isConnected(): Boolean = connectedFlag.get() && authenticatedFlag.get()

    fun currentEntities(): Map<String, HaEntityTileState> = entities.toMap()

    fun connect(rawUrl: String, allowInsecureLocal: Boolean = false) {
        val wsUrl = normalizeWebSocketUrl(rawUrl)
        if (wsUrl.isNullOrBlank()) {
            disconnect(HaIntegrationLinkState.READY_UNCONFIGURED, "HA URL not set")
            return
        }
        HaNetworkPolicy.tokenTransportError(wsUrl, allowInsecureLocal)?.let { reason ->
            disconnect(HaIntegrationLinkState.READY_UNCONFIGURED, reason)
            return
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) {
            disconnect(HaIntegrationLinkState.READY_UNCONFIGURED, "HA access token missing")
            return
        }
        if (wsUrl == activeWsUrl && !manualDisconnect.get() && (activeSocket != null || isConnected())) {
            return
        }

        reconnectJob?.cancel()
        reconnectJob = null
        activeSocket?.close(1000, "reconfigure")
        activeSocket = null
        activeWsUrl = wsUrl
        insecureLocal = allowInsecureLocal
        manualDisconnect.set(false)
        backoffAttempt = 0
        openSocket(wsUrl)
    }

    fun disconnect(
        targetState: HaIntegrationLinkState = HaIntegrationLinkState.DISABLED,
        detail: String? = null
    ) {
        manualDisconnect.set(true)
        reconnectJob?.cancel()
        reconnectJob = null
        activeWsUrl = null
        connectedFlag.set(false)
        authenticatedFlag.set(false)
        val sock = activeSocket
        activeSocket = null
        sock?.close(1000, "ha_disabled")
        failPendingAssist("HA disconnected")
        entities.clear()
        onEntitiesUpdated(emptyMap())
        updateLinkState(targetState, detail)
    }

    fun callEntityAction(entityId: String, currentIsOn: Boolean): Boolean {
        val socket = activeSocket ?: return false
        if (!isConnected()) return false
        val domain = entityId.substringBefore('.', "homeassistant")
        val service = when (domain) {
            "scene", "script" -> "turn_on"
            "cover" -> if (currentIsOn) "close_cover" else "open_cover"
            "button", "input_button" -> "press"
            else -> "toggle"
        }
        val frame = buildJsonObject {
            put("id", nextMsgId.getAndIncrement())
            put("type", "call_service")
            put("domain", domain)
            put("service", service)
            put("target", buildJsonObject { put("entity_id", entityId) })
        }
        return socket.send(frame.toString())
    }

    suspend fun runAssistFastPath(
        utterance: String,
        conversationId: String? = null,
        timeoutMs: Long = 2_500L
    ): HaAssistOutcome {
        val socket = activeSocket
        if (socket == null || !isConnected()) {
            return HaAssistOutcome.Escalate("ha_disconnected")
        }
        val clean = utterance.trim()
        if (clean.isEmpty()) {
            return HaAssistOutcome.Escalate("empty_utterance")
        }

        val reqId = nextMsgId.getAndIncrement()
        val deferred = CompletableDeferred<HaAssistOutcome>()
        pendingAssistRuns[reqId] = deferred

        val payload = buildJsonObject {
            put("id", reqId)
            put("type", "assist_pipeline/run")
            put("start_stage", "intent")
            put("end_stage", "intent")
            put("input", buildJsonObject { put("text", clean) })
            if (!conversationId.isNullOrBlank()) {
                put("conversation_id", conversationId)
            }
        }
        if (!socket.send(payload.toString())) {
            pendingAssistRuns.remove(reqId)
            return HaAssistOutcome.Escalate("send_failed")
        }

        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: HaAssistOutcome.Escalate("assist_timeout")
        } finally {
            pendingAssistRuns.remove(reqId)
        }
    }

    private fun openSocket(wsUrl: String) {
        updateLinkState(HaIntegrationLinkState.CONNECTING, null)
        val wsClient = baseHttpClient.newBuilder()
            .pingInterval(30, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .apply { if (!wsUrl.startsWith("wss://", ignoreCase = true)) dns(HaNetworkPolicy.trustedDns) }
            .build()

        activeSocket = wsClient.newWebSocket(Request.Builder().url(wsUrl).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (activeSocket !== webSocket || manualDisconnect.get()) {
                    webSocket.close(1000, "stale")
                    return
                }
                connectedFlag.set(true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (activeSocket !== webSocket) return
                handleMessage(webSocket, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (activeSocket !== webSocket) return
                connectedFlag.set(false)
                authenticatedFlag.set(false)
                activeSocket = null
                failPendingAssist("closed:$code")
                if (!manualDisconnect.get() && linkState != HaIntegrationLinkState.AUTH_ERROR) {
                    scheduleReconnect(wsUrl)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (activeSocket !== webSocket) return
                connectedFlag.set(false)
                authenticatedFlag.set(false)
                activeSocket = null
                val safeMsg = HaCredentialScrubber.redact(t.message ?: "connection failed", knownSecretsProvider())
                failPendingAssist(safeMsg)
                if (!manualDisconnect.get() && linkState != HaIntegrationLinkState.AUTH_ERROR) {
                    scheduleReconnect(wsUrl, safeMsg)
                }
            }
        })
    }

    private fun handleMessage(webSocket: WebSocket, raw: String) {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        when (obj["type"]?.jsonPrimitive?.content) {
            "auth_required" -> {
                val token = accessTokenProvider()?.trim().orEmpty()
                val auth = buildJsonObject {
                    put("type", "auth")
                    put("access_token", token)
                }
                webSocket.send(auth.toString())
            }
            "auth_ok" -> {
                authenticatedFlag.set(true)
                backoffAttempt = 0
                updateLinkState(HaIntegrationLinkState.CONNECTED, obj["ha_version"]?.jsonPrimitive?.content)
                // Fetch initial state snapshot and subscribe to live state_changed events.
                getStatesRequestId = nextMsgId.getAndIncrement()
                webSocket.send(
                    buildJsonObject {
                        put("id", getStatesRequestId)
                        put("type", "get_states")
                    }.toString()
                )
                webSocket.send(
                    buildJsonObject {
                        put("id", nextMsgId.getAndIncrement())
                        put("type", "subscribe_events")
                        put("event_type", "state_changed")
                    }.toString()
                )
            }
            "auth_invalid" -> {
                authenticatedFlag.set(false)
                manualDisconnect.set(true)
                updateLinkState(HaIntegrationLinkState.AUTH_ERROR, "Invalid HA access token")
                webSocket.close(4001, "auth_invalid")
            }
            "result" -> handleResultMessage(obj)
            "event" -> handleEventMessage(obj)
        }
    }

    private fun handleResultMessage(obj: JsonObject) {
        val id = obj["id"]?.jsonPrimitive?.intOrNull ?: return
        val success = obj["success"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
        if (!success) {
            pendingAssistRuns.remove(id)?.complete(HaAssistOutcome.Escalate("assist_result_error"))
            return
        }
        if (id == getStatesRequestId) {
            val resultArr = obj["result"] as? JsonArray ?: return
            entities.clear()
            for (item in resultArr) {
                parseEntityState(item)?.let { state ->
                    entities[state.entityId] = state
                }
            }
            onEntitiesUpdated(entities.toMap())
        }
    }

    private fun handleEventMessage(obj: JsonObject) {
        val id = obj["id"]?.jsonPrimitive?.intOrNull
        val eventObj = obj["event"] as? JsonObject ?: return
        val eventType = eventObj["event_type"]?.jsonPrimitive?.content ?: eventObj["type"]?.jsonPrimitive?.content

        if (eventType == "state_changed") {
            val newState = eventObj["data"]?.jsonObject?.get("new_state") ?: return
            parseEntityState(newState)?.let { tile ->
                val prev = entities.put(tile.entityId, tile)
                if (prev != tile) {
                    onEntitiesUpdated(entities.toMap())
                }
            }
            return
        }

        if (id == null) return
        val pending = pendingAssistRuns[id] ?: return
        when (eventType) {
            "intent-end" -> {
                val intentOutput = eventObj["data"]?.jsonObject?.get("intent_output") as? JsonObject
                val convId = intentOutput?.get("conversation_id")?.jsonPrimitive?.content
                val responseObj = intentOutput?.get("response") as? JsonObject
                val responseType = responseObj?.get("response_type")?.jsonPrimitive?.content.orEmpty()
                val speech = responseObj?.get("speech")?.jsonObject
                    ?.get("plain")?.jsonObject
                    ?.get("speech")?.jsonPrimitive?.content?.trim().orEmpty()

                val handled = (responseType == "action_done" || responseType == "query_answer") && speech.isNotEmpty()
                if (handled) {
                    pending.complete(HaAssistOutcome.Handled(speech, convId))
                } else {
                    val code = responseObj?.get("data")?.jsonObject?.get("code")?.jsonPrimitive?.content ?: responseType
                    pending.complete(HaAssistOutcome.Escalate("ha_assist:$code"))
                }
            }
            "error" -> {
                val code = eventObj["data"]?.jsonObject?.get("code")?.jsonPrimitive?.content ?: "assist_error"
                pending.complete(HaAssistOutcome.Escalate(code))
            }
            "run-end" -> {
                if (!pending.isCompleted) {
                    pending.complete(HaAssistOutcome.Escalate("run_end_no_intent"))
                }
            }
        }
    }

    private fun scheduleReconnect(wsUrl: String, reason: String? = null) {
        val delayMs = min(60_000L, 1_500L shl min(backoffAttempt, 5))
        backoffAttempt++
        updateLinkState(HaIntegrationLinkState.OFFLINE_DEGRADED, reason ?: "Retry in ${(delayMs + 999) / 1000}s")
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!manualDisconnect.get() && activeWsUrl == wsUrl) {
                openSocket(wsUrl)
            }
        }
    }

    private fun failPendingAssist(reason: String) {
        pendingAssistRuns.values.forEach { it.complete(HaAssistOutcome.Escalate(reason)) }
        pendingAssistRuns.clear()
    }

    private fun updateLinkState(next: HaIntegrationLinkState, detail: String?) {
        linkState = next
        onStateChanged(next, detail)
    }

    companion object {
        fun normalizeWebSocketUrl(raw: String?): String? {
            val trimmed = raw?.trim()?.trimEnd('/').orEmpty()
            if (trimmed.isEmpty()) return null
            val wsBase = when {
                trimmed.startsWith("ws://", ignoreCase = true) ||
                    trimmed.startsWith("wss://", ignoreCase = true) -> trimmed
                trimmed.startsWith("http://", ignoreCase = true) -> "ws://" + trimmed.substring(7)
                trimmed.startsWith("https://", ignoreCase = true) -> "wss://" + trimmed.substring(8)
                else -> "wss://$trimmed"
            }
            return if (wsBase.endsWith("/api/websocket", ignoreCase = true)) {
                wsBase
            } else {
                "$wsBase/api/websocket"
            }
        }

        internal fun parseEntityState(element: JsonElement): HaEntityTileState? {
            val obj = element as? JsonObject ?: return null
            val entityId = obj["entity_id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return null
            val rawState = obj["state"]?.jsonPrimitive?.content.orEmpty()
            val attrs = obj["attributes"] as? JsonObject
            val friendlyName = attrs?.get("friendly_name")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: entityId.substringAfter('.').replace('_', ' ').replaceFirstChar { it.uppercase(Locale.US) }
            val unit = attrs?.get("unit_of_measurement")?.jsonPrimitive?.content
            val domain = entityId.substringBefore('.', "switch")
            val isOn = rawState.equals("on", ignoreCase = true) ||
                rawState.equals("open", ignoreCase = true) ||
                rawState.equals("home", ignoreCase = true) ||
                rawState.equals("active", ignoreCase = true)
            val label = when {
                !unit.isNullOrBlank() && rawState.isNotBlank() -> "$rawState $unit"
                rawState.equals("on", ignoreCase = true) -> "ON"
                rawState.equals("off", ignoreCase = true) -> "OFF"
                domain == "scene" -> "Ready"
                else -> rawState.replaceFirstChar { it.uppercase(Locale.US) }
            }
            return HaEntityTileState(
                entityId = entityId,
                friendlyName = friendlyName,
                stateLabel = label,
                isOn = isOn,
                domain = domain
            )
        }

        suspend fun probeConnection(
            httpClient: OkHttpClient,
            rawUrl: String,
            accessToken: String?,
            knownSecrets: Collection<String> = emptyList(),
            allowInsecureLocal: Boolean = false
        ): Pair<Boolean, String> {
            val wsUrl = normalizeWebSocketUrl(rawUrl) ?: return false to "HA WS: URL not set"
            val token = accessToken?.trim().orEmpty()
            if (token.isEmpty()) return false to "HA WS: access token not set"
            HaNetworkPolicy.tokenTransportError(wsUrl, allowInsecureLocal)?.let { return false to "HA WS: $it" }
            val started = System.currentTimeMillis()
            val client = httpClient.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .apply { if (!wsUrl.startsWith("wss://", ignoreCase = true)) dns(HaNetworkPolicy.trustedDns) }
                .build()
            val result = CompletableDeferred<Pair<Boolean, String>>()
            val json = Json { ignoreUnknownKeys = true }
            val ws = runCatching {
                client.newWebSocket(Request.Builder().url(wsUrl).build(), object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
                        when (obj["type"]?.jsonPrimitive?.content) {
                            "auth_required" -> {
                                webSocket.send(
                                    buildJsonObject {
                                        put("type", "auth")
                                        put("access_token", token)
                                    }.toString()
                                )
                            }
                            "auth_ok" -> {
                                val elapsed = System.currentTimeMillis() - started
                                val ver = obj["ha_version"]?.jsonPrimitive?.content ?: "ok"
                                webSocket.close(1000, "probe_ok")
                                result.complete(true to "HA WS: OK $ver (${elapsed}ms)")
                            }
                            "auth_invalid" -> {
                                webSocket.close(4001, "auth_invalid")
                                result.complete(false to "HA WS: FAIL invalid access token")
                            }
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        val safeMsg = HaCredentialScrubber.redact(t.message ?: "handshake failed", knownSecrets)
                        result.complete(false to "HA WS: FAIL ($safeMsg)")
                    }
                })
            }.getOrElse { err ->
                return false to "HA WS: FAIL (${HaCredentialScrubber.redact(err.message, knownSecrets)})"
            }

            return withTimeoutOrNull(6_000L) { result.await() } ?: run {
                ws.cancel()
                false to "HA WS: TIMEOUT (>6s)"
            }
        }
    }
}
