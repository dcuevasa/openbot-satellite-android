package ai.openbot.satellite

import ai.openbot.satellite.core.contracts.AssistantSessionState
import ai.openbot.satellite.core.contracts.BackendProtocol
import ai.openbot.satellite.core.contracts.GatewayInboundEvent
import ai.openbot.satellite.core.contracts.GatewayLinkState
import ai.openbot.satellite.feature.ambient.AgendaItemFeed
import ai.openbot.satellite.feature.ambient.AmbientUiPreferences
import ai.openbot.satellite.feature.ambient.ForecastInterval
import ai.openbot.satellite.feature.ambient.WeatherFeed
import ai.openbot.satellite.feature.ambient.WeatherIconKind
import ai.openbot.satellite.feature.openbot.AndroidKeystoreSecretStore
import ai.openbot.satellite.feature.openbot.ConnectionTestReport
import ai.openbot.satellite.feature.openbot.CredentialRedactor
import ai.openbot.satellite.feature.openbot.GatewayConnectionConfig
import ai.openbot.satellite.feature.openbot.HubBackendMode
import ai.openbot.satellite.feature.openbot.HubBackendSettings
import ai.openbot.satellite.feature.openbot.HubConnectionTester
import ai.openbot.satellite.feature.openbot.OpenAiChatAgent
import ai.openbot.satellite.feature.openbot.OpenAiSttProvider
import ai.openbot.satellite.feature.openbot.OpenAiTtsProvider
import ai.openbot.satellite.feature.openbot.OpenBotGatewayClient
import ai.openbot.satellite.feature.openbot.PcmWavCodec
import ai.openbot.satellite.feature.openbot.RemotePcmAudioPlayer
import ai.openbot.satellite.feature.openbot.ResolvedHubRouting
import ai.openbot.satellite.feature.openbot.SecretVault
import ai.openbot.satellite.feature.openbot.StageEndpointResolver
import ai.openbot.satellite.feature.voice.LocalOfflineTurnHandler
import ai.openbot.satellite.feature.voice.LocalTier0ActionKind
import ai.openbot.satellite.feature.voice.LocalTurnOutcome
import ai.openbot.satellite.feature.voice.VoiceTurnDelegate
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class HubLinkSnapshot(
    val linkState: GatewayLinkState = GatewayLinkState.DISABLED_LOCAL_ONLY,
    val statusLabel: String = GatewayLinkState.DISABLED_LOCAL_ONLY.defaultLabel,
    val detail: String? = null,
    val activeBackendSummary: String = "Offline Local (M3)",
    val lastTestSummary: String? = null
)

interface HybridOrchestratorCallbacks {
    fun onLinkSnapshotChanged(snapshot: HubLinkSnapshot)
    fun onTurnCaptionUpdated(turnToken: Long, state: AssistantSessionState, caption: String)
    fun onDelegatedReplyReady(
        turnToken: Long,
        outcome: LocalTurnOutcome,
        externalSpeaker: ((onDone: () -> Unit) -> Unit)?,
        listenForFollowUp: Boolean
    )
    fun onProactiveAnnouncement(
        text: String,
        sourceLabel: String,
        externalSpeaker: ((onDone: () -> Unit) -> Unit)?,
        listenForFollowUp: Boolean
    )
    fun onRemoteCancelRequested()
    fun onWeatherWidgetPushed(feed: WeatherFeed)
    fun onAgendaWidgetPushed(items: List<AgendaItemFeed>)
    fun onPinboardWidgetPushed(payload: ai.openbot.satellite.core.contracts.GatewayPinboardPayload)
    fun onTier0Action(outcome: LocalTurnOutcome)
}

/**
 * Coordinates M4 remote delegation (OpenBot Gateway WebSocket + OpenAI-compatible
 * STT/LLM/TTS with per-stage overrides) on top of the M3 local voice pipeline.
 *
 * Strictly degrades to Tier-0 offline local commands and offline `AndroidTtsProvider`
 * whenever remote backends are unconfigured or unreachable. Never logs tokens/keys.
 */
class HybridVoiceOrchestrator(
    context: Context,
    private val callbacks: HybridOrchestratorCallbacks
) : VoiceTurnDelegate {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val secretVault: SecretVault = AndroidKeystoreSecretStore(context)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val remoteAudioPlayer = RemotePcmAudioPlayer()
    private val connectionTester = HubConnectionTester(httpClient)

    private val gatewayClient = OpenBotGatewayClient(
        baseHttpClient = httpClient,
        secretVault = secretVault,
        deviceIdProvider = { currentSettings.deviceId },
        roomLabelProvider = { currentRoomLabel },
        scope = scope,
        onInboundEvent = ::handleGatewayInboundEvent
    )

    private val openAiStt = OpenAiSttProvider(
        httpClient = httpClient,
        endpointUrlProvider = { currentRouting.stt.endpointUrl.orEmpty() },
        modelProvider = { currentSettings.sttModel },
        apiKeyProvider = { StageEndpointResolver.resolveApiKey(secretVault, currentRouting.stt.secretKeySlot) },
        knownSecretsProvider = { secretVault.allKnownValues() }
    )

    private val openAiChat = OpenAiChatAgent(
        httpClient = httpClient,
        endpointUrlProvider = { currentRouting.llm.endpointUrl.orEmpty() },
        modelProvider = { currentSettings.llmModel },
        systemPromptProvider = { currentSettings.systemPrompt },
        apiKeyProvider = { StageEndpointResolver.resolveApiKey(secretVault, currentRouting.llm.secretKeySlot) },
        knownSecretsProvider = { secretVault.allKnownValues() }
    )

    private val openAiTts = OpenAiTtsProvider(
        httpClient = httpClient,
        endpointUrlProvider = { currentRouting.tts.endpointUrl.orEmpty() },
        modelProvider = { currentSettings.ttsModel },
        defaultVoiceProvider = { currentSettings.ttsVoice },
        apiKeyProvider = { StageEndpointResolver.resolveApiKey(secretVault, currentRouting.tts.secretKeySlot) },
        knownSecretsProvider = { secretVault.allKnownValues() }
    )

    @Volatile
    private var currentSettings: HubBackendSettings = HubBackendSettings()

    @Volatile
    private var currentRouting: ResolvedHubRouting = StageEndpointResolver.resolve(currentSettings)

    @Volatile
    private var currentRoomLabel: String = "ORBIT"

    @Volatile
    private var lastTestSummary: String? = null

    @Volatile
    private var linkSnapshot: HubLinkSnapshot = HubLinkSnapshot()

    private val lastActiveTurnToken = AtomicLong(0L)

    init {
        gatewayClient.setStateChangeListener { state, detail ->
            val label = when (state) {
                GatewayLinkState.CONNECTED -> "Gateway Live"
                GatewayLinkState.CONNECTING -> "Connecting…"
                GatewayLinkState.RECONNECTING_BACKOFF -> "Reconnecting…"
                GatewayLinkState.AUTH_ERROR -> "Auth Error"
                GatewayLinkState.OFFLINE_DEGRADED -> "Offline • Local"
                GatewayLinkState.READY_UNCONFIGURED -> "Hub Unset"
                GatewayLinkState.DISABLED_LOCAL_ONLY -> "Local M3"
            }
            publishSnapshot(state, label, detail)
        }
    }

    fun currentSnapshot(): HubLinkSnapshot = linkSnapshot

    fun hasRemoteTurnPath(): Boolean =
        currentRouting.stt.isRemoteConfigured || currentRouting.llm.isRemoteConfigured

    fun stopExternalPlayback() {
        remoteAudioPlayer.stop()
    }

    fun applyPreferences(prefs: AmbientUiPreferences) {
        currentRoomLabel = prefs.roomLabel.ifBlank { "ORBIT" }
        val nextSettings = HubBackendSettings.fromModuleSettings(prefs.moduleSettings)
        val nextRouting = StageEndpointResolver.resolve(nextSettings)
        val prevGateway = currentRouting.gatewayWsUrl
        val prevActive = currentRouting.isGatewayActive

        currentSettings = nextSettings
        currentRouting = nextRouting

        scope.launch {
            val nextGwUrl = nextRouting.gatewayWsUrl
            if (nextRouting.isGatewayActive && !nextGwUrl.isNullOrBlank()) {
                if (nextGwUrl != prevGateway || !prevActive || !gatewayClient.isConnected()) {
                    gatewayClient.connect(
                        GatewayConnectionConfig(
                            endpointUrl = nextGwUrl,
                            protocol = BackendProtocol.OPENBOT_GATEWAY
                        )
                    )
                }
            } else {
                gatewayClient.disconnect()
                val (st, label, detail) = when {
                    nextRouting.llm.protocol == BackendProtocol.OPENAI_COMPATIBLE ||
                        nextRouting.stt.protocol == BackendProtocol.OPENAI_COMPATIBLE ->
                        Triple(GatewayLinkState.CONNECTED, "OpenAI Ready", nextSettings.llmModel)
                    nextSettings.backendMode == HubBackendMode.OFFLINE_LOCAL ->
                        Triple(GatewayLinkState.DISABLED_LOCAL_ONLY, "Local M3", "Offline local mode")
                    else ->
                        Triple(GatewayLinkState.READY_UNCONFIGURED, "Hub Unset", "Configure endpoint in Hub & Voice")
                }
                publishSnapshot(st, label, detail)
            }
        }
    }

    fun saveSecret(key: String, rawValue: String?, prefs: AmbientUiPreferences) {
        secretVault.putSecret(key, rawValue)
        if (currentRouting.isGatewayActive && !currentRouting.gatewayWsUrl.isNullOrBlank()) {
            scope.launch {
                gatewayClient.disconnect()
                gatewayClient.connect(
                    GatewayConnectionConfig(
                        endpointUrl = currentRouting.gatewayWsUrl!!,
                        protocol = BackendProtocol.OPENBOT_GATEWAY
                    )
                )
            }
        } else {
            applyPreferences(prefs)
        }
    }

    fun testConnectionAsync(prefs: AmbientUiPreferences, onComplete: (ConnectionTestReport) -> Unit) {
        val settings = HubBackendSettings.fromModuleSettings(prefs.moduleSettings)
        scope.launch {
            val report = connectionTester.testConnection(settings, secretVault)
            lastTestSummary = buildString {
                append(report.summary)
                if (report.details.isNotEmpty()) {
                    append('\n').append(report.details.joinToString("\n"))
                }
            }
            publishSnapshot(linkSnapshot.linkState, linkSnapshot.statusLabel, linkSnapshot.detail)
            onComplete(report)
        }
    }

    override fun onUtteranceCaptured(
        turnToken: Long,
        pcm16kSamples: ShortArray,
        listenDurationMs: Long,
        activeWakePhrase: String
    ) {
        lastActiveTurnToken.set(turnToken)
        if (!hasRemoteTurnPath()) {
            val local = LocalOfflineTurnHandler.buildM3AudioCapturedReply(
                activeWakePhrase = activeWakePhrase,
                speechDurationMs = listenDurationMs,
                preRollMs = 500
            )
            callbacks.onDelegatedReplyReady(turnToken, local, null, false)
            return
        }

        val routing = currentRouting
        val settings = currentSettings
        scope.launch {
            val startedMs = System.currentTimeMillis()
            val ackJob = launch {
                delay(1_500L)
                if (lastActiveTurnToken.get() == turnToken) {
                    callbacks.onTurnCaptionUpdated(turnToken, AssistantSessionState.THINKING, "Working on it…")
                }
            }

            try {
                // Stage 1: Speech-to-Text
                val transcript = when (routing.stt.protocol) {
                    BackendProtocol.OPENAI_COMPATIBLE -> {
                        callbacks.onTurnCaptionUpdated(turnToken, AssistantSessionState.THINKING, "Transcribing…")
                        val wavBytes = PcmWavCodec.encodePcm16MonoWav(pcm16kSamples, sampleRateHz = 16_000)
                        openAiStt.transcribe(wavBytes, languageTag = null)
                    }
                    BackendProtocol.OPENBOT_GATEWAY -> {
                        callbacks.onTurnCaptionUpdated(turnToken, AssistantSessionState.THINKING, "Transcribing via Gateway…")
                        val wavBytes = PcmWavCodec.encodePcm16MonoWav(pcm16kSamples, sampleRateHz = 16_000)
                        gatewayClient.transcribe(wavBytes, languageTag = null)
                    }
                    else -> ""
                }.trim()

                if (transcript.isNotEmpty()) {
                    Log.i(TAG, "STT completed (${transcript.length} chars) via ${routing.stt.protocol}")
                    callbacks.onTurnCaptionUpdated(turnToken, AssistantSessionState.THINKING, "“$transcript”")

                    // Stage 2: Tier-0 offline fast path (executes immediately even while online).
                    val tier0 = LocalOfflineTurnHandler.evaluateTier0Command(transcript)
                    if (tier0 != null) {
                        ackJob.cancel()
                        callbacks.onTier0Action(tier0)
                        emitAuditEvent(transcript, tier0.replyText, tier = "tier0", latencyMs = System.currentTimeMillis() - startedMs)
                        callbacks.onDelegatedReplyReady(turnToken, tier0, null, false)
                        return@launch
                    }
                }

                // Stage 3: Conversation Agent / LLM with streaming deltas
                val promptForAgent = transcript.ifEmpty {
                    "$activeWakePhrase voice clip (${String.format(java.util.Locale.US, "%.1f", listenDurationMs / 1000f)}s)"
                }
                val answer: String = when (routing.llm.protocol) {
                    BackendProtocol.OPENBOT_GATEWAY -> {
                        gatewayClient.streamUtterance(promptForAgent, sessionId = "turn-$turnToken") { _, acc ->
                            ackJob.cancel()
                            callbacks.onTurnCaptionUpdated(turnToken, AssistantSessionState.THINKING, acc.takeLast(140))
                        }
                    }
                    BackendProtocol.OPENAI_COMPATIBLE -> {
                        openAiChat.streamUtterance(promptForAgent, sessionId = "turn-$turnToken") { _, acc ->
                            ackJob.cancel()
                            callbacks.onTurnCaptionUpdated(turnToken, AssistantSessionState.THINKING, acc.takeLast(140))
                        }
                    }
                    else -> {
                        ackJob.cancel()
                        LocalOfflineTurnHandler.buildM3AudioCapturedReply(
                            activeWakePhrase = activeWakePhrase,
                            speechDurationMs = listenDurationMs,
                            preRollMs = 500
                        ).replyText
                    }
                }.ifBlank { "Done." }
                ackJob.cancel()

                // Stage 4: Optional remote TTS with automatic offline fallback
                val remoteSpeaker = buildRemoteTtsSpeakerOrNull(routing, answer)
                val sourceLabel = when (routing.llm.protocol) {
                    BackendProtocol.OPENBOT_GATEWAY -> "OpenBot Gateway"
                    BackendProtocol.OPENAI_COMPATIBLE -> settings.llmModel
                    else -> "On-Device M3"
                }
                val outcome = LocalTurnOutcome(
                    promptSummary = promptForAgent,
                    replyText = answer,
                    sourceLabel = sourceLabel
                )
                emitAuditEvent(promptForAgent, answer, tier = sourceLabel, latencyMs = System.currentTimeMillis() - startedMs)
                callbacks.onDelegatedReplyReady(turnToken, outcome, remoteSpeaker, false)
            } catch (err: Exception) {
                ackJob.cancel()
                val safeMsg = CredentialRedactor.redact(err.message ?: "Remote error", secretVault.allKnownValues())
                Log.w(TAG, "Delegated voice turn fell back to local mode: $safeMsg")
                publishSnapshot(GatewayLinkState.OFFLINE_DEGRADED, "Offline • Local", safeMsg.take(64))
                val fallback = LocalTurnOutcome(
                    promptSummary = "$activeWakePhrase (Offline fallback)",
                    replyText = "Backend unreachable — local commands are still ready.",
                    sourceLabel = "Offline Fallback",
                    actionKind = LocalTier0ActionKind.NONE
                )
                callbacks.onDelegatedReplyReady(turnToken, fallback, null, false)
            }
        }
    }

    private suspend fun buildRemoteTtsSpeakerOrNull(
        routing: ResolvedHubRouting,
        text: String
    ): ((onDone: () -> Unit) -> Unit)? {
        if (routing.tts.protocol != BackendProtocol.OPENAI_COMPATIBLE || text.isBlank()) {
            return null
        }
        return runCatching {
            val clip = openAiTts.synthesizeClip(text, voiceId = currentSettings.ttsVoice)
            if (clip.pcm16Le.isEmpty()) null else { onDone: () -> Unit ->
                remoteAudioPlayer.playAsync(clip, onDone)
            }
        }.onFailure { err ->
            val safeMsg = CredentialRedactor.redact(err.message ?: "TTS error", secretVault.allKnownValues())
            Log.w(TAG, "Remote TTS failed, falling back to AndroidTtsProvider: $safeMsg")
        }.getOrNull()
    }

    private fun handleGatewayInboundEvent(event: GatewayInboundEvent) {
        when (event) {
            is GatewayInboundEvent.Announce -> {
                scope.launch {
                    val speaker = buildRemoteTtsSpeakerOrNull(currentRouting, event.text)
                    callbacks.onProactiveAnnouncement(
                        text = event.text,
                        sourceLabel = event.title ?: if (event.openMicForReply) "Gateway Ask" else "Gateway Announce",
                        externalSpeaker = speaker,
                        listenForFollowUp = event.openMicForReply
                    )
                }
            }
            is GatewayInboundEvent.CancelTurn -> {
                remoteAudioPlayer.stop()
                callbacks.onRemoteCancelRequested()
            }
            is GatewayInboundEvent.WidgetPush -> {
                event.weather?.let { w ->
                    callbacks.onWeatherWidgetPushed(
                        WeatherFeed(
                            location = w.location,
                            currentTempCelsius = w.currentTempCelsius,
                            conditionLabel = w.conditionLabel,
                            highCelsius = w.highCelsius,
                            lowCelsius = w.lowCelsius,
                            iconNameToKind(w.iconName),
                            isCached = false,
                            cacheAgeMinutes = 0,
                            isDemoPreview = false,
                            forecast = w.forecast.map { f ->
                                ForecastInterval(f.timeLabel, f.tempCelsius, iconNameToKind(f.iconName))
                            }
                        )
                    )
                }
                event.agenda?.let { items ->
                    callbacks.onAgendaWidgetPushed(
                        items.map { a -> AgendaItemFeed(a.timeLabel, a.title, a.relativeLabel) }
                    )
                }
                event.pinboard?.let { p ->
                    callbacks.onPinboardWidgetPushed(p)
                }
            }
        }
    }

    private fun iconNameToKind(raw: String): WeatherIconKind =
        WeatherIconKind.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
            ?: WeatherIconKind.PARTLY_CLOUDY

    private fun emitAuditEvent(transcript: String, outcome: String, tier: String, latencyMs: Long) {
        if (!gatewayClient.isConnected()) return
        gatewayClient.sendTelemetryOrAudit(
            type = "intent.result",
            payload = buildJsonObject {
                put("tier", tier)
                put("transcript", transcript.take(200))
                put("outcome", outcome.take(240))
                put("latency_ms", latencyMs)
            }
        )
    }

    private fun publishSnapshot(state: GatewayLinkState, label: String, detail: String?) {
        val summary = buildString {
            append("Mode: ${currentSettings.backendMode.label}")
            append(" • STT: ${currentRouting.stt.protocol.name}")
            append(" • LLM: ${currentRouting.llm.protocol.name}")
            append(" • TTS: ${currentRouting.tts.protocol.name}")
        }
        val next = HubLinkSnapshot(
            linkState = state,
            statusLabel = label,
            detail = detail,
            activeBackendSummary = summary,
            lastTestSummary = lastTestSummary
        )
        linkSnapshot = next
        callbacks.onLinkSnapshotChanged(next)
    }

    fun release() {
        remoteAudioPlayer.release()
        gatewayClient.release()
        scope.cancel()
    }

    companion object {
        private const val TAG = "HybridVoiceOrchestrator"
    }
}
