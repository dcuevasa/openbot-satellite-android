package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.BackendProtocol
import ai.openbot.satellite.core.contracts.BundledWakeWord
import ai.openbot.satellite.core.contracts.ExecutionLocality
import ai.openbot.satellite.core.contracts.PipelineRoutingProfile
import ai.openbot.satellite.core.contracts.StageBackendConfig
import ai.openbot.satellite.core.contracts.WakeWordPolicy

data class ResolvedStageBinding(
    val protocol: BackendProtocol,
    val endpointUrl: String?,
    val modelOrVoiceId: String?,
    val secretKeySlot: String?,
    val offlineFallbackToLocal: Boolean = true
) {
    val isRemoteConfigured: Boolean
        get() = protocol != BackendProtocol.ON_DEVICE && !endpointUrl.isNullOrBlank()
}

data class ResolvedHubRouting(
    val stt: ResolvedStageBinding,
    val llm: ResolvedStageBinding,
    val tts: ResolvedStageBinding,
    val gatewayWsUrl: String?,
    val isGatewayActive: Boolean
) {
    fun toPipelineRoutingProfile(
        activeWakeWord: BundledWakeWord = WakeWordPolicy.DEFAULT_WAKE_WORD
    ): PipelineRoutingProfile = PipelineRoutingProfile(
        wakeWord = StageBackendConfig(ExecutionLocality.ON_DEVICE, BackendProtocol.ON_DEVICE, modelOrVoiceId = activeWakeWord.modelId),
        vad = StageBackendConfig(ExecutionLocality.ON_DEVICE, BackendProtocol.ON_DEVICE, modelOrVoiceId = WakeWordPolicy.SPEECH_GATE_VAD_MODEL_ID),
        stt = stt.toStageBackendConfig(),
        agent = llm.toStageBackendConfig(),
        tts = tts.toStageBackendConfig()
    )

    private fun ResolvedStageBinding.toStageBackendConfig(): StageBackendConfig =
        if (isRemoteConfigured) {
            StageBackendConfig(
                locality = ExecutionLocality.REMOTE_BACKEND,
                protocol = protocol,
                endpointUri = endpointUrl,
                modelOrVoiceId = modelOrVoiceId,
                offlineFallbackToLocal = offlineFallbackToLocal
            )
        } else {
            StageBackendConfig(
                locality = ExecutionLocality.ON_DEVICE,
                protocol = BackendProtocol.ON_DEVICE,
                modelOrVoiceId = modelOrVoiceId,
                offlineFallbackToLocal = true
            )
        }
}

/**
 * Pure-Kotlin resolver mapping [HubBackendSettings] + per-stage overrides to
 * concrete endpoint URLs, protocols, secret slot lookups, and [PipelineRoutingProfile].
 */
object StageEndpointResolver {

    /**
     * Normalizes an OpenAI-compatible base URL and appends [v1SubPath] (e.g. `"audio/transcriptions"`)
     * without producing duplicate `/v1/v1` segments or missing slashes.
     */
    fun resolveOpenAiEndpoint(baseUrl: String, v1SubPath: String): String {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (cleanBase.isEmpty()) return ""
        val cleanSub = v1SubPath.trim().trimStart('/')
        val baseWithV1 = if (cleanBase.endsWith("/v1", ignoreCase = true)) {
            cleanBase
        } else {
            "$cleanBase/v1"
        }
        return "$baseWithV1/$cleanSub"
    }

    fun resolveApiKey(secrets: SecretVault, stageSecretSlot: String?): String? {
        if (!stageSecretSlot.isNullOrBlank()) {
            secrets.getSecret(stageSecretSlot)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return secrets.getSecret(SecretKeys.OPENAI_API_KEY)?.takeIf { it.isNotBlank() }
    }

    fun resolve(
        settings: HubBackendSettings,
        haEnabled: Boolean = false,
        wyomingSttEndpoint: String = "",
        wyomingTtsEndpoint: String = ""
    ): ResolvedHubRouting {
        val hasGatewayUrl = settings.gatewayWsUrl.isNotBlank()
        val hasOpenAiUrl = settings.openAiBaseUrl.isNotBlank()

        val sttChoice = if (settings.perStageOverridesEnabled) settings.sttStage else StageOverrideChoice.AUTO
        val llmChoice = if (settings.perStageOverridesEnabled) settings.llmStage else StageOverrideChoice.AUTO
        val ttsChoice = if (settings.perStageOverridesEnabled) settings.ttsStage else StageOverrideChoice.AUTO

        val sttBinding = resolveStt(settings, sttChoice, hasGatewayUrl, hasOpenAiUrl, haEnabled, wyomingSttEndpoint)
        val llmBinding = resolveLlm(settings, llmChoice, hasGatewayUrl, hasOpenAiUrl)
        val ttsBinding = resolveTts(settings, ttsChoice, hasGatewayUrl, hasOpenAiUrl, haEnabled, wyomingTtsEndpoint)

        val gatewayActive = hasGatewayUrl && (
            settings.backendMode == HubBackendMode.OPENBOT_GATEWAY ||
                sttBinding.protocol == BackendProtocol.OPENBOT_GATEWAY ||
                llmBinding.protocol == BackendProtocol.OPENBOT_GATEWAY
            )

        return ResolvedHubRouting(
            stt = sttBinding,
            llm = llmBinding,
            tts = ttsBinding,
            gatewayWsUrl = settings.gatewayWsUrl.takeIf { it.isNotBlank() },
            isGatewayActive = gatewayActive
        )
    }

    private fun resolveStt(
        s: HubBackendSettings,
        choice: StageOverrideChoice,
        hasGateway: Boolean,
        hasOpenAi: Boolean,
        haEnabled: Boolean,
        wyomingSttEndpoint: String
    ): ResolvedStageBinding {
        val effectiveBase = s.sttBaseUrlOverride.takeIf { s.perStageOverridesEnabled && it.isNotBlank() }
            ?: s.openAiBaseUrl
        val explicitChoice = when (choice) {
            StageOverrideChoice.AUTO -> when (s.backendMode) {
                HubBackendMode.OPENBOT_GATEWAY -> if (hasGateway) StageOverrideChoice.OPENBOT_GATEWAY else if (hasOpenAi) StageOverrideChoice.OPENAI_HTTP else StageOverrideChoice.ON_DEVICE
                HubBackendMode.OPENAI_COMPATIBLE -> if (hasOpenAi) StageOverrideChoice.OPENAI_HTTP else StageOverrideChoice.ON_DEVICE
                HubBackendMode.OFFLINE_LOCAL -> StageOverrideChoice.ON_DEVICE
            }
            else -> choice
        }
        return when (explicitChoice) {
            StageOverrideChoice.OPENBOT_GATEWAY -> if (hasGateway) {
                ResolvedStageBinding(BackendProtocol.OPENBOT_GATEWAY, s.gatewayWsUrl, s.sttModel, SecretKeys.GATEWAY_TOKEN)
            } else localBinding(s.sttModel)
            StageOverrideChoice.OPENAI_HTTP -> if (effectiveBase.isNotBlank()) {
                ResolvedStageBinding(
                    BackendProtocol.OPENAI_COMPATIBLE,
                    resolveOpenAiEndpoint(effectiveBase, "audio/transcriptions"),
                    s.sttModel,
                    SecretKeys.STT_API_KEY
                )
            } else localBinding(s.sttModel)
            StageOverrideChoice.WYOMING_TCP -> {
                val ep = s.sttBaseUrlOverride.ifBlank { wyomingSttEndpoint }.trim()
                if (haEnabled && ep.isNotBlank()) {
                    ResolvedStageBinding(BackendProtocol.WYOMING, ep, "wyoming-stt", null)
                } else localBinding(null)
            }
            else -> localBinding(null)
        }
    }

    private fun resolveLlm(
        s: HubBackendSettings,
        choice: StageOverrideChoice,
        hasGateway: Boolean,
        hasOpenAi: Boolean
    ): ResolvedStageBinding {
        val effectiveBase = s.llmBaseUrlOverride.takeIf { s.perStageOverridesEnabled && it.isNotBlank() }
            ?: s.openAiBaseUrl
        val explicitChoice = when (choice) {
            StageOverrideChoice.AUTO -> when (s.backendMode) {
                HubBackendMode.OPENBOT_GATEWAY -> if (hasGateway) StageOverrideChoice.OPENBOT_GATEWAY else if (hasOpenAi) StageOverrideChoice.OPENAI_HTTP else StageOverrideChoice.ON_DEVICE
                HubBackendMode.OPENAI_COMPATIBLE -> if (hasOpenAi) StageOverrideChoice.OPENAI_HTTP else StageOverrideChoice.ON_DEVICE
                HubBackendMode.OFFLINE_LOCAL -> StageOverrideChoice.ON_DEVICE
            }
            else -> choice
        }
        return when (explicitChoice) {
            StageOverrideChoice.OPENBOT_GATEWAY -> if (hasGateway) {
                ResolvedStageBinding(BackendProtocol.OPENBOT_GATEWAY, s.gatewayWsUrl, s.llmModel, SecretKeys.GATEWAY_TOKEN)
            } else localBinding(null)
            StageOverrideChoice.OPENAI_HTTP -> if (effectiveBase.isNotBlank()) {
                ResolvedStageBinding(
                    BackendProtocol.OPENAI_COMPATIBLE,
                    resolveOpenAiEndpoint(effectiveBase, "chat/completions"),
                    s.llmModel,
                    SecretKeys.LLM_API_KEY
                )
            } else localBinding(null)
            else -> localBinding(null)
        }
    }

    private fun resolveTts(
        s: HubBackendSettings,
        choice: StageOverrideChoice,
        hasGateway: Boolean,
        hasOpenAi: Boolean,
        haEnabled: Boolean,
        wyomingTtsEndpoint: String
    ): ResolvedStageBinding {
        val effectiveBase = s.ttsBaseUrlOverride.takeIf { s.perStageOverridesEnabled && it.isNotBlank() }
            ?: s.openAiBaseUrl
        val explicitChoice = when (choice) {
            StageOverrideChoice.AUTO -> when (s.backendMode) {
                HubBackendMode.OPENAI_COMPATIBLE -> if (hasOpenAi) StageOverrideChoice.OPENAI_HTTP else StageOverrideChoice.ON_DEVICE
                HubBackendMode.OPENBOT_GATEWAY -> if (hasOpenAi) StageOverrideChoice.OPENAI_HTTP else StageOverrideChoice.ON_DEVICE
                HubBackendMode.OFFLINE_LOCAL -> StageOverrideChoice.ON_DEVICE
            }
            else -> choice
        }
        return when (explicitChoice) {
            StageOverrideChoice.OPENAI_HTTP -> if (effectiveBase.isNotBlank()) {
                ResolvedStageBinding(
                    BackendProtocol.OPENAI_COMPATIBLE,
                    resolveOpenAiEndpoint(effectiveBase, "audio/speech"),
                    "${s.ttsModel}:${s.ttsVoice}",
                    SecretKeys.TTS_API_KEY
                )
            } else localBinding(null)
            StageOverrideChoice.WYOMING_TCP -> {
                val ep = s.ttsBaseUrlOverride.ifBlank { wyomingTtsEndpoint }.trim()
                if (haEnabled && ep.isNotBlank()) {
                    ResolvedStageBinding(BackendProtocol.WYOMING, ep, s.ttsVoice, null)
                } else localBinding(null)
            }
            StageOverrideChoice.OPENBOT_GATEWAY -> if (hasGateway) {
                ResolvedStageBinding(BackendProtocol.OPENBOT_GATEWAY, s.gatewayWsUrl, s.ttsVoice, SecretKeys.GATEWAY_TOKEN)
            } else localBinding(null)
            else -> localBinding(null)
        }
    }

    private fun localBinding(modelOrVoiceId: String?): ResolvedStageBinding =
        ResolvedStageBinding(
            protocol = BackendProtocol.ON_DEVICE,
            endpointUrl = null,
            modelOrVoiceId = modelOrVoiceId,
            secretKeySlot = null,
            offlineFallbackToLocal = true
        )
}
