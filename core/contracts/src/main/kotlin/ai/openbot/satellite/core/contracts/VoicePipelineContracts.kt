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

enum class BundledWakeWord(
    val modelId: String,
    val displayPhrase: String,
    val manifestAssetPath: String
) {
    OKAY_NABU("okay_nabu", "Okay Nabu", "microwakeword/v2/okay_nabu.json"),
    HEY_JARVIS("hey_jarvis", "Hey Jarvis", "microwakeword/v2/hey_jarvis.json")
}

object WakeWordPolicy {
    val DEFAULT_WAKE_WORD: BundledWakeWord = BundledWakeWord.OKAY_NABU
    val GOOGLE_HOME_SAFE_ALTERNATIVE: BundledWakeWord = BundledWakeWord.HEY_JARVIS
    const val SPEECH_GATE_VAD_MODEL_ID: String = "microwakeword_v2_vad"
    const val SPEECH_GATE_VAD_ASSET_PATH: String = "microwakeword/v2/vad.json"

    private val FORBIDDEN_MAINSTREAM_TRIGGERS: Set<String> = setOf(
        "alexa",
        "echo",
        "hey google",
        "okay google",
        "ok google",
        "hey siri",
        "siri"
    )

    fun isAllowedBundledTrigger(phrase: String): Boolean {
        val normalized = phrase.trim().lowercase().replace(Regex("\\s+"), " ")
        return normalized.isNotEmpty() && normalized !in FORBIDDEN_MAINSTREAM_TRIGGERS
    }
}

data class PipelineRoutingProfile(
    val wakeWord: StageBackendConfig = StageBackendConfig(
        locality = ExecutionLocality.ON_DEVICE,
        protocol = BackendProtocol.ON_DEVICE,
        modelOrVoiceId = WakeWordPolicy.DEFAULT_WAKE_WORD.modelId
    ),
    val vad: StageBackendConfig = StageBackendConfig(
        locality = ExecutionLocality.ON_DEVICE,
        protocol = BackendProtocol.ON_DEVICE,
        modelOrVoiceId = WakeWordPolicy.SPEECH_GATE_VAD_MODEL_ID
    ),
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
