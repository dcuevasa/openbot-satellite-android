package ai.openbot.satellite.core.contracts

enum class ExecutionLocality {
    ON_DEVICE,
    REMOTE_BACKEND
}

enum class BackendProtocol {
    ON_DEVICE,
    WYOMING,
    OPENAI_COMPATIBLE,
    HA_ASSIST,
    ESPHOME_NATIVE,
    OPENBOT_GATEWAY
}

enum class AssistantSessionState {
    IDLE,
    WAKE_DETECTED,
    LISTENING,
    THINKING,
    SPEAKING,
    ANNOUNCING,
    OFFLINE_DEGRADED
}

data class StageBackendConfig(
    val locality: ExecutionLocality,
    val protocol: BackendProtocol,
    val endpointUri: String? = null,
    val modelOrVoiceId: String? = null,
    val offlineFallbackToLocal: Boolean = true
) {
    init {
        if (locality == ExecutionLocality.ON_DEVICE) {
            require(protocol == BackendProtocol.ON_DEVICE) {
                "ON_DEVICE stages must use BackendProtocol.ON_DEVICE."
            }
        } else {
            require(protocol != BackendProtocol.ON_DEVICE) {
                "REMOTE_BACKEND stages must specify a network protocol."
            }
            require(!endpointUri.isNullOrBlank()) {
                "REMOTE_BACKEND stages require a non-blank endpointUri."
            }
        }
    }
}

data class PipelineRoutingProfile(
    val wakeWord: StageBackendConfig = StageBackendConfig(ExecutionLocality.ON_DEVICE, BackendProtocol.ON_DEVICE),
    val vad: StageBackendConfig = StageBackendConfig(ExecutionLocality.ON_DEVICE, BackendProtocol.ON_DEVICE),
    val stt: StageBackendConfig = StageBackendConfig(ExecutionLocality.ON_DEVICE, BackendProtocol.ON_DEVICE),
    val agent: StageBackendConfig = StageBackendConfig(
        locality = ExecutionLocality.REMOTE_BACKEND,
        protocol = BackendProtocol.OPENBOT_GATEWAY,
        endpointUri = "wss://openbot.tailnet.internal/ws/satellite",
        offlineFallbackToLocal = true
    ),
    val tts: StageBackendConfig = StageBackendConfig(ExecutionLocality.ON_DEVICE, BackendProtocol.ON_DEVICE)
)

interface WakeWordEngine {
    val engineId: String
    suspend fun initialize()
    fun feedPcm16k(samples: ShortArray, count: Int): String?
    suspend fun release()
}

interface VadEngine {
    val engineId: String
    fun isSpeechActive(samples: ShortArray, count: Int): Boolean
    fun reset()
}

interface SttProvider {
    val providerId: String
    val protocol: BackendProtocol
    suspend fun transcribe(pcm16kMono: ByteArray, languageTag: String? = null): String
}

interface ConversationAgent {
    val agentId: String
    val protocol: BackendProtocol
    suspend fun handleUtterance(utterance: String, sessionId: String): String
}

interface TtsProvider {
    val providerId: String
    val protocol: BackendProtocol
    suspend fun synthesizePcm(text: String, voiceId: String? = null): ByteArray
}
