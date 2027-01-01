package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.AgentDeltaConsumer
import ai.openbot.satellite.core.contracts.BackendProtocol
import ai.openbot.satellite.core.contracts.GatewayInboundEvent
import ai.openbot.satellite.core.contracts.GatewayLinkState
import ai.openbot.satellite.core.contracts.StreamingConversationAgent
import ai.openbot.satellite.core.contracts.SttProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Primary OpenBot Gateway WebSocket transport (`wss://` / `ws://`) with:
 * - Bearer auth token read solely from [SecretVault] (never logged)
 * - 25 s WebSocket keepalive ping
 * - Capped exponential-backoff reconnect (halts on HTTP 401/403 AUTH_ERROR)
 * - Sequence tracking (`last_seq`) for lossless reconnect resume
 * - Streaming turn replies (`transcript` -> `response.text` deltas)
 * - Binary PCM audio upload (`16-byte corr_id` header + raw 16 kHz PCM16 mono)
 * - Inbound push events (`announce`, `ask`, `cancel`, `widget.push`)
 */
class OpenBotGatewayClient(
    private val baseHttpClient: OkHttpClient,
    private val secretVault: SecretVault,
    private val deviceIdProvider: () -> String = { HubBackendSettings.DEFAULT_DEVICE_ID },
    private val roomLabelProvider: () -> String = { "ASSISTANT" },
    private val backoffPolicy: ExponentialBackoffPolicy = ExponentialBackoffPolicy(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onInboundEvent: (GatewayInboundEvent) -> Unit = {}
) : OpenBotGatewayTransport, SttProvider, StreamingConversationAgent {

    override val providerId: String = "openbot_gateway_stt"
    override val agentId: String = "openbot_gateway_agent"
    override val protocol: BackendProtocol = BackendProtocol.OPENBOT_GATEWAY

    private val _linkState = MutableStateFlow(GatewayLinkState.READY_UNCONFIGURED)
    val linkState: StateFlow<GatewayLinkState> = _linkState.asStateFlow()

    private val outboundSeq = AtomicLong(0L)
    private val lastServerSeq = AtomicLong(0L)
    private val connectedFlag = AtomicBoolean(false)
    private val manualDisconnect = AtomicBoolean(true)

    @Volatile
    private var activeConfig: GatewayConnectionConfig? = null

    @Volatile
    private var activeSocket: WebSocket? = null

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var stateChangeListener: ((GatewayLinkState, String?) -> Unit)? = null

    private data class PendingTextTurn(
        val buffer: StringBuilder = StringBuilder(),
        val onDelta: AgentDeltaConsumer,
        val deferred: CompletableDeferred<String> = CompletableDeferred()
    )

    private val pendingTextTurns = ConcurrentHashMap<String, PendingTextTurn>()
    private val pendingSttTurns = ConcurrentHashMap<String, CompletableDeferred<String>>()

    fun setStateChangeListener(listener: ((GatewayLinkState, String?) -> Unit)?) {
        stateChangeListener = listener
    }

    override suspend fun connect(config: GatewayConnectionConfig) {
        val cleanUrl = config.endpointUrl.trim()
        if (cleanUrl.isEmpty()) {
            disconnect()
            updateState(GatewayLinkState.READY_UNCONFIGURED, "Gateway URL not set")
            return
        }
        val previous = activeConfig
        if (previous?.endpointUrl == cleanUrl && !manualDisconnect.get() && (connectedFlag.get() || activeSocket != null)) {
            return
        }

        reconnectJob?.cancel()
        reconnectJob = null
        activeSocket?.close(1000, "reconfigure")
        activeSocket = null

        activeConfig = config.copy(endpointUrl = cleanUrl)
        manualDisconnect.set(false)
        backoffPolicy.reset()
        openSocket(config.copy(endpointUrl = cleanUrl))
    }

    override suspend fun disconnect() {
        manualDisconnect.set(true)
        reconnectJob?.cancel()
        reconnectJob = null
        connectedFlag.set(false)
        val socket = activeSocket
        activeSocket = null
        socket?.close(1000, "client_disconnect")
        failAllPending("Gateway disconnected")
        updateState(GatewayLinkState.DISABLED_LOCAL_ONLY, null)
    }

    override fun isConnected(): Boolean = connectedFlag.get()

    fun sendTelemetryOrAudit(type: String, payload: JsonObject, corrId: String = GatewayEnvelopeCodec.newId()): Boolean {
        val socket = activeSocket ?: return false
        if (!connectedFlag.get()) return false
        val frame = GatewayEnvelopeCodec.encode(
            type = type,
            deviceId = deviceIdProvider(),
            seq = outboundSeq.incrementAndGet(),
            corrId = corrId,
            payload = payload
        )
        return socket.send(frame)
    }

    override suspend fun transcribe(pcm16kMono: ByteArray, languageTag: String?): String {
        val socket = activeSocket
        if (socket == null || !connectedFlag.get()) {
            throw IOException("OpenBot Gateway is not connected.")
        }
        val corrId = GatewayEnvelopeCodec.newId()
        val deferred = CompletableDeferred<String>()
        pendingSttTurns[corrId] = deferred

        val rawPcm = PcmWavCodec.decodeWavOrPcm(pcm16kMono, defaultSampleRateHz = 16_000).pcm16Le
        val startSent = socket.send(
            GatewayEnvelopeCodec.encode(
                type = "audio.start",
                deviceId = deviceIdProvider(),
                seq = outboundSeq.incrementAndGet(),
                corrId = corrId,
                payload = buildJsonObject {
                    put("sample_rate_hz", 16_000)
                    put("channels", 1)
                    put("encoding", "pcm_s16le")
                    if (!languageTag.isNullOrBlank()) {
                        put("language", languageTag)
                    }
                }
            )
        )
        if (!startSent) {
            pendingSttTurns.remove(corrId)
            throw IOException("Failed sending audio.start frame to Gateway.")
        }

        // Stream binary PCM chunks (32 KB max per frame for responsive multiplexing).
        var offset = 0
        while (offset < rawPcm.size) {
            val end = minOf(rawPcm.size, offset + BINARY_CHUNK_BYTES)
            val chunk = rawPcm.copyOfRange(offset, end)
            val frame = GatewayEnvelopeCodec.encodeBinaryAudioFrame(corrId, chunk)
            socket.send(frame.toByteString())
            offset = end
        }

        socket.send(
            GatewayEnvelopeCodec.encode(
                type = "audio.end",
                deviceId = deviceIdProvider(),
                seq = outboundSeq.incrementAndGet(),
                corrId = corrId
            )
        )

        return try {
            withTimeout(STT_TIMEOUT_MS) { deferred.await() }
        } finally {
            pendingSttTurns.remove(corrId)
        }
    }

    override suspend fun handleUtterance(utterance: String, sessionId: String): String =
        streamUtterance(utterance, sessionId)

    override suspend fun streamUtterance(
        utterance: String,
        sessionId: String,
        onDelta: AgentDeltaConsumer
    ): String {
        val socket = activeSocket
        if (socket == null || !connectedFlag.get()) {
            throw IOException("OpenBot Gateway is not connected.")
        }
        val corrId = GatewayEnvelopeCodec.newId()
        val pending = PendingTextTurn(onDelta = onDelta)
        pendingTextTurns[corrId] = pending

        val sent = socket.send(
            GatewayEnvelopeCodec.encode(
                type = "transcript",
                deviceId = deviceIdProvider(),
                seq = outboundSeq.incrementAndGet(),
                corrId = corrId,
                payload = buildJsonObject {
                    put("text", utterance)
                    put("session_id", sessionId)
                }
            )
        )
        if (!sent) {
            pendingTextTurns.remove(corrId)
            throw IOException("Failed sending transcript to Gateway.")
        }

        return try {
            withTimeout(TURN_TIMEOUT_MS) { pending.deferred.await() }
        } finally {
            pendingTextTurns.remove(corrId)
        }
    }

    fun release() {
        manualDisconnect.set(true)
        reconnectJob?.cancel()
        activeSocket?.close(1000, "release")
        activeSocket = null
        connectedFlag.set(false)
        failAllPending("Gateway client released")
    }

    private fun openSocket(config: GatewayConnectionConfig) {
        updateState(
            if (backoffPolicy.currentAttempt() > 0) GatewayLinkState.RECONNECTING_BACKOFF else GatewayLinkState.CONNECTING,
            null
        )
        val wsClient = baseHttpClient.forEndpoint(config.endpointUrl).newBuilder()
            .pingInterval(config.heartbeatIntervalSec.coerceAtLeast(10).toLong(), TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()

        val reqBuilder = Request.Builder().url(config.endpointUrl)
        secretVault.getSecret(SecretKeys.GATEWAY_TOKEN)?.trim()?.takeIf { it.isNotEmpty() }?.let { token ->
            reqBuilder.header("Authorization", "Bearer $token")
        }

        activeSocket = wsClient.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (activeSocket !== webSocket || manualDisconnect.get()) {
                    webSocket.close(1000, "stale")
                    return
                }
                connectedFlag.set(true)
                backoffPolicy.reset()
                updateState(GatewayLinkState.CONNECTED, null)

                val hello = GatewayEnvelopeCodec.encode(
                    type = "hello",
                    deviceId = deviceIdProvider(),
                    seq = outboundSeq.incrementAndGet(),
                    payload = buildJsonObject {
                        put("room", roomLabelProvider())
                        put("last_seq", lastServerSeq.get())
                        put("client", "openbot-satellite-android")
                    }
                )
                webSocket.send(hello)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleTextFrame(webSocket, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (activeSocket !== webSocket) return
                connectedFlag.set(false)
                activeSocket = null
                failAllPending("Gateway closed ($code)")
                if (!manualDisconnect.get()) {
                    if (code == 4001 || code == 4003) {
                        updateState(GatewayLinkState.AUTH_ERROR, "Authentication rejected")
                    } else {
                        scheduleReconnect()
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (activeSocket !== webSocket) return
                connectedFlag.set(false)
                activeSocket = null
                val httpCode = response?.code
                val safeMsg = CredentialRedactor.redact(t.message ?: "Connection failed", secretVault.allKnownValues())
                failAllPending(safeMsg)
                if (manualDisconnect.get()) return
                if (httpCode == 401 || httpCode == 403) {
                    updateState(GatewayLinkState.AUTH_ERROR, "HTTP $httpCode auth error")
                } else {
                    scheduleReconnect()
                }
            }
        })
    }

    private fun handleTextFrame(webSocket: WebSocket, raw: String) {
        val env = GatewayEnvelopeCodec.decode(raw) ?: return
        if (env.seq > lastServerSeq.get()) {
            lastServerSeq.set(env.seq)
        }
        when (env.type) {
            "ping" -> {
                webSocket.send(
                    GatewayEnvelopeCodec.encode(
                        type = "pong",
                        deviceId = deviceIdProvider(),
                        seq = outboundSeq.incrementAndGet(),
                        corrId = env.corrId
                    )
                )
            }
            "auth.ok" -> updateState(GatewayLinkState.CONNECTED, null)
            "auth.error" -> {
                updateState(GatewayLinkState.AUTH_ERROR, "Gateway rejected credentials")
                manualDisconnect.set(true)
                webSocket.close(4001, "auth_error")
            }
            "transcript" -> {
                val text = env.payload.let { GatewayEnvelopeCodec.run { it.str("text") } }.orEmpty()
                pendingSttTurns.remove(env.corrId)?.complete(text)
            }
            "response.ack" -> Unit
            "response.text" -> {
                val pending = pendingTextTurns[env.corrId] ?: return
                val delta = GatewayEnvelopeCodec.run { env.payload.str("delta") }
                val fullText = GatewayEnvelopeCodec.run { env.payload.str("text") }
                val done = GatewayEnvelopeCodec.run { env.payload.bool("done") } ?: (delta == null && fullText != null)

                if (!delta.isNullOrEmpty()) {
                    pending.buffer.append(delta)
                    pending.onDelta.onTextDelta(delta, pending.buffer.toString())
                } else if (!fullText.isNullOrEmpty()) {
                    val prev = pending.buffer.toString()
                    pending.buffer.setLength(0)
                    pending.buffer.append(fullText)
                    val emitted = if (fullText.startsWith(prev)) fullText.removePrefix(prev) else fullText
                    if (emitted.isNotEmpty()) {
                        pending.onDelta.onTextDelta(emitted, fullText)
                    }
                }
                if (done) {
                    pendingTextTurns.remove(env.corrId)
                    pending.deferred.complete(pending.buffer.toString().trim())
                }
            }
            "error" -> {
                val safeMsg = CredentialRedactor.redact(
                    GatewayEnvelopeCodec.run { env.payload.str("message") } ?: "Gateway error",
                    secretVault.allKnownValues()
                )
                pendingSttTurns.remove(env.corrId)?.completeExceptionally(IOException(safeMsg))
                pendingTextTurns.remove(env.corrId)?.deferred?.completeExceptionally(IOException(safeMsg))
            }
            else -> {
                GatewayEnvelopeCodec.parseInboundEvent(env)?.let(onInboundEvent)
            }
        }
    }

    private fun scheduleReconnect() {
        val cfg = activeConfig ?: return
        if (manualDisconnect.get()) return
        val delayMs = backoffPolicy.nextDelayMs()
        updateState(GatewayLinkState.OFFLINE_DEGRADED, "Retry in ${((delayMs + 999) / 1000)}s")
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!manualDisconnect.get()) {
                openSocket(cfg)
            }
        }
    }

    private fun failAllPending(reason: String) {
        val err = IOException(reason)
        pendingTextTurns.values.forEach { it.deferred.completeExceptionally(err) }
        pendingTextTurns.clear()
        pendingSttTurns.values.forEach { it.completeExceptionally(err) }
        pendingSttTurns.clear()
    }

    private fun updateState(next: GatewayLinkState, detail: String?) {
        _linkState.value = next
        stateChangeListener?.invoke(next, detail)
    }

    companion object {
        private const val BINARY_CHUNK_BYTES = 32_768
        private const val STT_TIMEOUT_MS = 20_000L
        private const val TURN_TIMEOUT_MS = 45_000L
    }
}
