package ai.openbot.satellite

import ai.openbot.satellite.core.contracts.AssistantSessionState
import ai.openbot.satellite.core.contracts.BundledWakeWord
import ai.openbot.satellite.core.contracts.GatewayLinkState
import ai.openbot.satellite.core.contracts.GatewayPinboardPayload
import ai.openbot.satellite.core.contracts.HaEntityTileState
import ai.openbot.satellite.core.contracts.HaIntegrationLinkState
import ai.openbot.satellite.core.contracts.WakeWordPolicy
import ai.openbot.satellite.feature.ambient.AgendaItemFeed
import ai.openbot.satellite.feature.ambient.AmbientPreferencesStore
import ai.openbot.satellite.feature.ambient.AmbientUiDefaults
import ai.openbot.satellite.feature.ambient.AmbientUiPreferences
import ai.openbot.satellite.feature.ambient.NightDimPolicy
import ai.openbot.satellite.feature.ambient.WeatherFeed
import ai.openbot.satellite.feature.openbot.ConnectionTestReport
import ai.openbot.satellite.feature.openbot.SecretKeys
import ai.openbot.satellite.feature.voice.AndroidTtsProvider
import ai.openbot.satellite.feature.voice.AudioPipelineSnapshot
import ai.openbot.satellite.feature.voice.LocalTurnOutcome
import ai.openbot.satellite.feature.voice.SingleOwnerAudioPipeline
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArraySet

enum class ServiceRuntimeState {
    STOPPED,
    RUNNING_FOREGROUND,
    DEFERRED_NO_MIC_PERMISSION,
    DEFERRED_FOREGROUND_RESTRICTED
}

data class VoicePipelineTelemetry(
    val serviceState: ServiceRuntimeState = ServiceRuntimeState.STOPPED,
    val isAudioRecordActive: Boolean = false,
    val isMicMuted: Boolean = false,
    val activeWakeWord: BundledWakeWord = WakeWordPolicy.DEFAULT_WAKE_WORD,
    val isEngineLoaded: Boolean = false,
    val isVadLoaded: Boolean = false,
    val isAecActive: Boolean = false,
    val isSystemTtsReady: Boolean = false,
    val sessionState: AssistantSessionState = AssistantSessionState.IDLE,
    val wakeDetectionsCount: Long = 0L,
    val lastWakeProbability: Float = 0f,
    val lastError: String? = null,
    val hubLinkState: GatewayLinkState = GatewayLinkState.DISABLED_LOCAL_ONLY,
    val hubStatusLabel: String = GatewayLinkState.DISABLED_LOCAL_ONLY.defaultLabel,
    val hubDetail: String? = null,
    val hubBackendSummary: String = "Offline Local (M3)",
    val hubLastTestSummary: String? = null,
    val haLinkState: HaIntegrationLinkState = HaIntegrationLinkState.DISABLED,
    val haStatusSummary: String = "Disabled (0 sockets / 0 mDNS)"
)

interface VoiceServiceEventListener {
    fun onSessionStateChanged(state: AssistantSessionState, displayText: String?) {}
    fun onLiveRmsChanged(rms: Float) {}
    fun onTurnCompleted(outcome: LocalTurnOutcome) {}
    fun onTelemetryChanged(telemetry: VoicePipelineTelemetry) {}
    fun onWeatherWidgetPushed(feed: WeatherFeed) {}
    fun onAgendaWidgetPushed(items: List<AgendaItemFeed>) {}
    fun onPinboardWidgetPushed(payload: GatewayPinboardPayload) {}
    fun onTier0ActionRequested(outcome: LocalTurnOutcome) {}
    fun onHaEntitiesChanged(linkState: HaIntegrationLinkState, entities: Map<String, HaEntityTileState>) {}
    fun onHaMicMuteCommand(muted: Boolean) {}
    fun onHaNightDimCommand(dimmed: Boolean) {}
    fun onHaWakeWordCommand(wakeWordId: String) {}
    fun onExternalPreferencesReloadRequested() {}
}

/**
 * Android 10–15 safe foreground microphone service and sole owner of the
 * M3 on-device voice pipeline plus the M4 [HybridVoiceOrchestrator].
 */
class VoiceSatelliteService : Service() {

    private var ttsProvider: AndroidTtsProvider? = null
    private var audioPipeline: SingleOwnerAudioPipeline? = null
    private var orchestrator: HybridVoiceOrchestrator? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        activeInstance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SATELLITE -> {
                stopPipeline()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                updateRuntimeState(ServiceRuntimeState.STOPPED)
                return START_NOT_STICKY
            }
            ACTION_DEBUG_INJECT_WAV -> {
                if (BuildConfig.DEBUG) {
                    val wavPath = intent.getStringExtra(EXTRA_WAV_PATH)
                    if (!wavPath.isNullOrBlank()) {
                        handleDebugWavInjection(wavPath)
                    }
                }
                return if (isRunning()) START_STICKY else START_NOT_STICKY
            }
            ACTION_DEBUG_APPLY_JSON_CONFIG -> {
                if (BuildConfig.DEBUG) {
                    val cfgPath = intent.getStringExtra(EXTRA_CONFIG_PATH)
                    if (!cfgPath.isNullOrBlank()) {
                        handleDebugJsonConfig(cfgPath)
                    }
                }
                return if (isRunning()) START_STICKY else START_NOT_STICKY
            }
        }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            updateRuntimeState(ServiceRuntimeState.DEFERRED_NO_MIC_PERMISSION)
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            updateRuntimeState(ServiceRuntimeState.RUNNING_FOREGROUND)
            startPipelineIfNeeded()
            START_STICKY
        } catch (_: RuntimeException) {
            updateRuntimeState(ServiceRuntimeState.DEFERRED_FOREGROUND_RESTRICTED)
            stopSelf()
            START_NOT_STICKY
        }
    }

    private fun startPipelineIfNeeded() {
        if (audioPipeline != null) {
            publishTelemetry()
            return
        }
        val prefs = AmbientPreferencesStore(this).load()
        val initialWake = SingleOwnerAudioPipeline.wakeWordForPhrase(prefs.activeWakePhrase)
        val sensitivityOffset = SingleOwnerAudioPipeline.sensitivityOffsetForMode(
            prefs.moduleSettings["wakeSensitivity"]
        )

        val tts = AndroidTtsProvider(this).also {
            it.initialize()
            ttsProvider = it
        }

        val hybrid = HybridVoiceOrchestrator(
            context = this,
            callbacks = object : HybridOrchestratorCallbacks {
                override fun onLinkSnapshotChanged(snapshot: HubLinkSnapshot) {
                    publishTelemetry()
                }

                override fun onHaEntitiesChanged(
                    linkState: HaIntegrationLinkState,
                    entities: Map<String, HaEntityTileState>
                ) {
                    for (listener in eventListeners) {
                        listener.onHaEntitiesChanged(linkState, entities)
                    }
                }

                override fun onHaMicMuteCommand(muted: Boolean) {
                    for (listener in eventListeners) {
                        listener.onHaMicMuteCommand(muted)
                    }
                }

                override fun onHaNightDimCommand(dimmed: Boolean) {
                    for (listener in eventListeners) {
                        listener.onHaNightDimCommand(dimmed)
                    }
                }

                override fun onHaWakeWordCommand(wakeWordId: String) {
                    for (listener in eventListeners) {
                        listener.onHaWakeWordCommand(wakeWordId)
                    }
                }

                override fun onTurnCaptionUpdated(
                    turnToken: Long,
                    state: AssistantSessionState,
                    caption: String
                ) {
                    audioPipeline?.updateActiveTurnCaption(turnToken, state, caption)
                }

                override fun onDelegatedReplyReady(
                    turnToken: Long,
                    outcome: LocalTurnOutcome,
                    externalSpeaker: ((onDone: () -> Unit) -> Unit)?,
                    listenForFollowUp: Boolean
                ) {
                    audioPipeline?.speakDelegatedReply(
                        turnToken = turnToken,
                        outcome = outcome,
                        externalSpeaker = externalSpeaker,
                        listenForFollowUp = listenForFollowUp
                    )
                }

                override fun onProactiveAnnouncement(
                    text: String,
                    sourceLabel: String,
                    externalSpeaker: ((onDone: () -> Unit) -> Unit)?,
                    listenForFollowUp: Boolean
                ) {
                    audioPipeline?.presentProactiveAnnouncement(
                        text = text,
                        sourceLabel = sourceLabel,
                        externalSpeaker = externalSpeaker,
                        listenForFollowUp = listenForFollowUp
                    )
                }

                override fun onRemoteCancelRequested() {
                    audioPipeline?.cancelActiveTurn()
                }

                override fun onWeatherWidgetPushed(feed: WeatherFeed) {
                    for (listener in eventListeners) {
                        listener.onWeatherWidgetPushed(feed)
                    }
                }

                override fun onAgendaWidgetPushed(items: List<AgendaItemFeed>) {
                    for (listener in eventListeners) {
                        listener.onAgendaWidgetPushed(items)
                    }
                }

                override fun onPinboardWidgetPushed(payload: GatewayPinboardPayload) {
                    for (listener in eventListeners) {
                        listener.onPinboardWidgetPushed(payload)
                    }
                }

                override fun onTier0Action(outcome: LocalTurnOutcome) {
                    for (listener in eventListeners) {
                        listener.onTier0ActionRequested(outcome)
                    }
                }
            }
        ).also { orchestrator = it }

        val pipeline = SingleOwnerAudioPipeline(
            context = this,
            ttsProvider = tts,
            onStateChanged = { state, displayText ->
                for (listener in eventListeners) {
                    listener.onSessionStateChanged(state, displayText)
                }
                publishTelemetry()
            },
            onLiveRmsChanged = { rms ->
                for (listener in eventListeners) {
                    listener.onLiveRmsChanged(rms)
                }
            },
            onTurnCompleted = { outcome ->
                for (listener in eventListeners) {
                    listener.onTurnCompleted(outcome)
                }
            },
            onSnapshotChanged = { snap ->
                publishTelemetry(snap)
            }
        )
        pipeline.setTurnDelegate(hybrid)
        pipeline.setExternalSpeakerStopper { hybrid.stopExternalPlayback() }
        audioPipeline = pipeline

        pipeline.start(
            initialWakeWord = initialWake,
            initialMuted = prefs.isMicMuted,
            sensitivityOffset = sensitivityOffset
        )
        hybrid.applyPreferences(prefs)
        publishTelemetry(pipeline.currentSnapshot())
    }

    private fun stopPipeline() {
        orchestrator?.release()
        orchestrator = null
        audioPipeline?.stop()
        audioPipeline = null
        ttsProvider?.release()
        ttsProvider = null
        publishTelemetry(AudioPipelineSnapshot())
    }

    private fun handleDebugWavInjection(wavPath: String) {
        val pipeline = audioPipeline ?: run {
            Log.w(TAG, "Cannot inject WAV: pipeline not started.")
            return
        }
        val file = File(wavPath)
        val allowedDir = cacheDir.canonicalPath
        val resolved = runCatching { file.canonicalPath }.getOrNull()
        if (resolved == null || !resolved.startsWith(allowedDir) || !file.exists()) {
            Log.w(TAG, "Ignoring debug WAV outside cacheDir or missing: $wavPath")
            return
        }
        runCatching {
            val pcm = decodePcm16MonoWav(file.readBytes())
            if (pcm.isNotEmpty()) {
                pipeline.injectPcmForVerification(pcm)
            }
        }.onFailure { err ->
            Log.w(TAG, "Debug WAV decode failed: ${err.message}")
        }
    }

    private fun handleDebugJsonConfig(configPath: String) {
        val file = File(configPath)
        val allowedDir = cacheDir.canonicalPath
        val resolved = runCatching { file.canonicalPath }.getOrNull()
        if (resolved == null || !resolved.startsWith(allowedDir) || !file.exists()) {
            Log.w(TAG, "Ignoring debug JSON config outside cacheDir or missing.")
            return
        }
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        // Immediately delete temporary config file so secrets never linger on disk.
        runCatching { file.delete() }
        if (raw.isNullOrBlank()) return

        runCatching {
            val root = Json { ignoreUnknownKeys = true }.parseToJsonElement(raw).jsonObject
            val store = AmbientPreferencesStore(this)
            var prefs = if (root["resetAll"]?.jsonPrimitive?.booleanOrNull == true) {
                orchestrator?.secretVault?.clearAll()
                AmbientUiPreferences().normalized()
            } else {
                store.load()
            }

            (root["moduleSettings"] as? JsonObject)?.forEach { (k, v) ->
                prefs = prefs.withControlValue(k, v.jsonPrimitive.content)
            }
            (root["enableSlots"] as? JsonArray)?.forEach { item ->
                val id = item.jsonPrimitive.content
                if (prefs.deckItems.any { it.slot.slotId == id }) {
                    prefs = prefs.setSlotEnabled(id, true)
                }
            }
            (root["disableSlots"] as? JsonArray)?.forEach { item ->
                val id = item.jsonPrimitive.content
                if (prefs.deckItems.any { it.slot.slotId == id }) {
                    prefs = prefs.setSlotEnabled(id, false)
                }
            }
            store.save(prefs)

            (root["secrets"] as? JsonObject)?.forEach { (k, v) ->
                if (k in SecretKeys.ALL) {
                    orchestrator?.secretVault?.putSecret(k, v.jsonPrimitive.content)
                }
            }

            orchestrator?.applyPreferences(prefs)
            if (root["runConnectionTest"]?.jsonPrimitive?.booleanOrNull == true) {
                orchestrator?.testConnectionAsync(prefs) { report ->
                    Log.i(TAG, "Debug connection test: ${report.summary} | ${report.details.joinToString("; ")}")
                }
            }
            for (listener in eventListeners) {
                listener.onExternalPreferencesReloadRequested()
            }
            publishTelemetry()
        }.onFailure { err ->
            Log.w(TAG, "Debug JSON config apply failed: ${err.javaClass.simpleName}")
        }
    }

    private fun publishTelemetry(snap: AudioPipelineSnapshot? = audioPipeline?.currentSnapshot()) {
        val s = snap ?: AudioPipelineSnapshot()
        val hub = orchestrator?.currentSnapshot() ?: HubLinkSnapshot()
        val next = VoicePipelineTelemetry(
            serviceState = runtimeState,
            isAudioRecordActive = s.isAudioRecordActive,
            isMicMuted = s.isMicMuted,
            activeWakeWord = s.activeWakeWord,
            isEngineLoaded = s.isEngineLoaded,
            isVadLoaded = s.isVadLoaded,
            isAecActive = s.isAecActive,
            isSystemTtsReady = ttsProvider?.isSystemTtsReady == true,
            sessionState = s.sessionState,
            wakeDetectionsCount = s.wakeDetectionsCount,
            lastWakeProbability = s.lastWakeProbability,
            lastError = s.lastError,
            hubLinkState = hub.linkState,
            hubStatusLabel = hub.statusLabel,
            hubDetail = hub.detail,
            hubBackendSummary = hub.activeBackendSummary,
            hubLastTestSummary = hub.lastTestSummary,
            haLinkState = hub.haLinkState,
            haStatusSummary = hub.haStatusSummary
        )
        telemetry = next
        for (listener in eventListeners) {
            listener.onTelemetryChanged(next)
        }
    }

    override fun onDestroy() {
        stopPipeline()
        if (activeInstance === this) {
            activeInstance = null
        }
        if (runtimeState == ServiceRuntimeState.RUNNING_FOREGROUND) {
            updateRuntimeState(ServiceRuntimeState.STOPPED)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

    companion object {
        private const val TAG = "VoiceSatelliteService"
        const val ACTION_STOP_SATELLITE = "ai.openbot.satellite.action.STOP_SATELLITE"
        const val ACTION_DEBUG_INJECT_WAV = "ai.openbot.satellite.action.DEBUG_INJECT_WAV"
        const val EXTRA_WAV_PATH = "wav_path"
        const val ACTION_DEBUG_APPLY_JSON_CONFIG = "ai.openbot.satellite.action.DEBUG_APPLY_JSON_CONFIG"
        const val EXTRA_CONFIG_PATH = "config_path"

        private const val CHANNEL_ID = "openbot_satellite_voice"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        private var activeInstance: VoiceSatelliteService? = null

        @Volatile
        var runtimeState: ServiceRuntimeState = ServiceRuntimeState.STOPPED
            private set

        @Volatile
        var telemetry: VoicePipelineTelemetry = VoicePipelineTelemetry()
            private set

        private val stateListeners = CopyOnWriteArraySet<(ServiceRuntimeState) -> Unit>()
        private val eventListeners = CopyOnWriteArraySet<VoiceServiceEventListener>()

        fun addStateListener(listener: (ServiceRuntimeState) -> Unit) {
            stateListeners.add(listener)
        }

        fun removeStateListener(listener: (ServiceRuntimeState) -> Unit) {
            stateListeners.remove(listener)
        }

        fun addVoiceEventListener(listener: VoiceServiceEventListener) {
            eventListeners.add(listener)
        }

        fun removeVoiceEventListener(listener: VoiceServiceEventListener) {
            eventListeners.remove(listener)
        }

        fun setActiveWakePhrase(phrase: String) {
            val target = SingleOwnerAudioPipeline.wakeWordForPhrase(phrase)
            activeInstance?.audioPipeline?.setWakeWord(target)
        }

        fun setMicMuted(muted: Boolean) {
            activeInstance?.audioPipeline?.setMuted(muted)
        }

        fun setWakeSensitivity(mode: String?) {
            activeInstance?.audioPipeline?.setSensitivityOffset(
                SingleOwnerAudioPipeline.sensitivityOffsetForMode(mode)
            )
        }

        fun applyHubPreferences(prefs: AmbientUiPreferences) {
            activeInstance?.orchestrator?.applyPreferences(prefs)
        }

        fun saveSecret(key: String, rawValue: String?, prefs: AmbientUiPreferences) {
            if (key !in SecretKeys.ALL) return
            activeInstance?.orchestrator?.saveSecret(key, rawValue, prefs)
        }

        fun maskedSecret(key: String): String =
            activeInstance?.orchestrator?.secretVault?.maskedPreview(key).orEmpty()

        fun clearAllSecrets() {
            activeInstance?.orchestrator?.secretVault?.clearAll()
        }

        fun generateHaNoisePsk(prefs: AmbientUiPreferences): String =
            activeInstance?.orchestrator?.generateAndStoreNoisePsk(prefs).orEmpty()

        fun toggleHaEntity(entityId: String, currentIsOn: Boolean) {
            activeInstance?.orchestrator?.toggleHaEntity(entityId, currentIsOn)
        }

        fun testHubConnection(prefs: AmbientUiPreferences, onComplete: (ConnectionTestReport) -> Unit) {
            val orch = activeInstance?.orchestrator
            if (orch == null) {
                onComplete(
                    ConnectionTestReport(
                        overallOk = false,
                        summary = "Voice service is not running.",
                        details = listOf("Grant microphone permission or start the service first.")
                    )
                )
                return
            }
            orch.testConnectionAsync(prefs, onComplete)
        }

        fun cancelActiveTurn() {
            activeInstance?.orchestrator?.stopExternalPlayback()
            activeInstance?.audioPipeline?.cancelActiveTurn()
        }

        fun triggerOfflineTtsTest(roomLabel: String) {
            val inst = activeInstance ?: return
            val activePhrase = telemetry.activeWakeWord.displayPhrase
            val engineMode = if (inst.ttsProvider?.isSystemTtsReady == true) "Android TTS" else "offline caption fallback"
            val reply = "Reboot Assistant voice is active in $roomLabel using $activePhrase with $engineMode."
            inst.audioPipeline?.triggerLocalSpeakTest(replyText = reply, promptSummary = "Offline TTS Check")
        }

        private fun updateRuntimeState(next: ServiceRuntimeState) {
            if (runtimeState == next) return
            runtimeState = next
            activeInstance?.publishTelemetry()
            for (listener in stateListeners) {
                listener(next)
            }
        }

        fun isRunning(): Boolean = runtimeState == ServiceRuntimeState.RUNNING_FOREGROUND

        private fun decodePcm16MonoWav(bytes: ByteArray): ShortArray {
            if (bytes.size <= 44) return ShortArray(0)
            var offset = 12
            var dataStart = 44
            var dataLen = bytes.size - 44
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            while (offset + 8 <= bytes.size) {
                val id = String(bytes, offset, 4, Charsets.US_ASCII)
                val chunkSize = bb.getInt(offset + 4)
                if (id == "data" && chunkSize > 0) {
                    dataStart = offset + 8
                    dataLen = minOf(chunkSize, bytes.size - dataStart)
                    break
                }
                if (chunkSize < 0) break
                offset += 8 + chunkSize + (chunkSize and 1)
            }
            val sampleCount = dataLen / 2
            val pcm = ShortArray(sampleCount)
            for (i in 0 until sampleCount) {
                pcm[i] = bb.getShort(dataStart + i * 2)
            }
            return pcm
        }
    }
}
