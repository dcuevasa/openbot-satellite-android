package ai.openbot.satellite.feature.openbot

enum class HubBackendMode(val id: String, val label: String) {
    OPENBOT_GATEWAY("openbot_gateway", "OpenBot Gateway"),
    OPENAI_COMPATIBLE("openai_compatible", "OpenAI-Compat"),
    OFFLINE_LOCAL("offline_local", "Offline Local");

    companion object {
        val DEFAULT: HubBackendMode = OFFLINE_LOCAL

        fun fromId(id: String?): HubBackendMode =
            entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

enum class StageOverrideChoice(val id: String, val label: String) {
    AUTO("auto", "Auto"),
    OPENBOT_GATEWAY("gateway_ws", "Gateway WS"),
    OPENAI_HTTP("openai_http", "OpenAI HTTP"),
    WYOMING_TCP("wyoming_tcp", "Wyoming TCP"),
    ON_DEVICE("on_device", "On-Device");

    companion object {
        val DEFAULT: StageOverrideChoice = AUTO

        fun fromId(id: String?): StageOverrideChoice =
            entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

object HubSettingKeys {
    const val BACKEND_MODE = "hub.backendMode"
    const val GATEWAY_WS_URL = "hub.gatewayWsUrl"
    const val DEVICE_ID = "hub.deviceId"
    const val OPENAI_BASE_URL = "hub.openAiBaseUrl"
    const val LLM_MODEL = "hub.llmModel"
    const val SYSTEM_PROMPT = "hub.systemPrompt"
    const val STT_MODEL = "hub.sttModel"
    const val TTS_MODEL = "hub.ttsModel"
    const val TTS_VOICE = "hub.ttsVoice"
    const val PER_STAGE_OVERRIDES_ENABLED = "hub.perStageOverridesEnabled"
    const val STT_STAGE = "hub.sttStage"
    const val STT_BASE_URL_OVERRIDE = "hub.sttBaseUrlOverride"
    const val LLM_STAGE = "hub.llmStage"
    const val LLM_BASE_URL_OVERRIDE = "hub.llmBaseUrlOverride"
    const val TTS_STAGE = "hub.ttsStage"
    const val TTS_BASE_URL_OVERRIDE = "hub.ttsBaseUrlOverride"
}

/**
 * Pure-Kotlin non-secret hub configuration stored inside `AmbientUiPreferences.moduleSettings`.
 * Secrets are strictly excluded and kept exclusively in [SecretVault].
 */
data class HubBackendSettings(
    val backendMode: HubBackendMode = HubBackendMode.DEFAULT,
    val gatewayWsUrl: String = "",
    val deviceId: String = DEFAULT_DEVICE_ID,
    val openAiBaseUrl: String = "",
    val llmModel: String = DEFAULT_LLM_MODEL,
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    val sttModel: String = DEFAULT_STT_MODEL,
    val ttsModel: String = DEFAULT_TTS_MODEL,
    val ttsVoice: String = DEFAULT_TTS_VOICE,
    val perStageOverridesEnabled: Boolean = false,
    val sttStage: StageOverrideChoice = StageOverrideChoice.AUTO,
    val sttBaseUrlOverride: String = "",
    val llmStage: StageOverrideChoice = StageOverrideChoice.AUTO,
    val llmBaseUrlOverride: String = "",
    val ttsStage: StageOverrideChoice = StageOverrideChoice.AUTO,
    val ttsBaseUrlOverride: String = ""
) {
    override fun toString(): String =
        "HubBackendSettings(mode=${backendMode.id}, deviceId=$deviceId, gatewayConfigured=${gatewayWsUrl.isNotBlank()}, " +
            "openAiConfigured=${openAiBaseUrl.isNotBlank()}, perStage=$perStageOverridesEnabled, " +
            "stt=${sttStage.id}, llm=${llmStage.id}, tts=${ttsStage.id})"

    companion object {
        const val DEFAULT_DEVICE_ID = "reboot-assistant"
        const val DEFAULT_LLM_MODEL = "gpt-4o-mini"
        const val DEFAULT_STT_MODEL = "whisper-1"
        const val DEFAULT_TTS_MODEL = "tts-1"
        const val DEFAULT_TTS_VOICE = "alloy"
        const val DEFAULT_SYSTEM_PROMPT =
            "You are Reboot Assistant, a concise, helpful home voice assistant. Reply in 1 to 2 short sentences suitable for speech."

        fun fromModuleSettings(map: Map<String, String>): HubBackendSettings = HubBackendSettings(
            backendMode = HubBackendMode.fromId(map[HubSettingKeys.BACKEND_MODE]),
            gatewayWsUrl = map[HubSettingKeys.GATEWAY_WS_URL]?.trim().orEmpty(),
            deviceId = map[HubSettingKeys.DEVICE_ID]?.trim()?.ifBlank { DEFAULT_DEVICE_ID } ?: DEFAULT_DEVICE_ID,
            openAiBaseUrl = map[HubSettingKeys.OPENAI_BASE_URL]?.trim().orEmpty(),
            llmModel = map[HubSettingKeys.LLM_MODEL]?.trim()?.ifBlank { DEFAULT_LLM_MODEL } ?: DEFAULT_LLM_MODEL,
            systemPrompt = map[HubSettingKeys.SYSTEM_PROMPT]?.trim()?.ifBlank { DEFAULT_SYSTEM_PROMPT } ?: DEFAULT_SYSTEM_PROMPT,
            sttModel = map[HubSettingKeys.STT_MODEL]?.trim()?.ifBlank { DEFAULT_STT_MODEL } ?: DEFAULT_STT_MODEL,
            ttsModel = map[HubSettingKeys.TTS_MODEL]?.trim()?.ifBlank { DEFAULT_TTS_MODEL } ?: DEFAULT_TTS_MODEL,
            ttsVoice = map[HubSettingKeys.TTS_VOICE]?.trim()?.ifBlank { DEFAULT_TTS_VOICE } ?: DEFAULT_TTS_VOICE,
            perStageOverridesEnabled = map[HubSettingKeys.PER_STAGE_OVERRIDES_ENABLED]?.toBooleanStrictOrNull() ?: false,
            sttStage = StageOverrideChoice.fromId(map[HubSettingKeys.STT_STAGE]),
            sttBaseUrlOverride = map[HubSettingKeys.STT_BASE_URL_OVERRIDE]?.trim().orEmpty(),
            llmStage = StageOverrideChoice.fromId(map[HubSettingKeys.LLM_STAGE]),
            llmBaseUrlOverride = map[HubSettingKeys.LLM_BASE_URL_OVERRIDE]?.trim().orEmpty(),
            ttsStage = StageOverrideChoice.fromId(map[HubSettingKeys.TTS_STAGE]),
            ttsBaseUrlOverride = map[HubSettingKeys.TTS_BASE_URL_OVERRIDE]?.trim().orEmpty()
        )
    }
}
