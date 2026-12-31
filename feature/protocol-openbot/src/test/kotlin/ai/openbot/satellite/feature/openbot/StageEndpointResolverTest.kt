package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.BackendProtocol
import ai.openbot.satellite.core.contracts.ExecutionLocality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StageEndpointResolverTest {

    @Test
    fun normalizesBaseUrlWithoutDuplicateV1Segments() {
        assertEquals("https://api.openai.com/v1/chat/completions", StageEndpointResolver.resolveOpenAiEndpoint("https://api.openai.com", "chat/completions"))
        assertEquals("https://api.openai.com/v1/chat/completions", StageEndpointResolver.resolveOpenAiEndpoint("https://api.openai.com/", "/chat/completions"))
        assertEquals("https://api.openai.com/v1/audio/speech", StageEndpointResolver.resolveOpenAiEndpoint("https://api.openai.com/v1", "audio/speech"))
        assertEquals("http://127.0.0.1:18765/v1/audio/transcriptions", StageEndpointResolver.resolveOpenAiEndpoint("http://127.0.0.1:18765/v1/", "audio/transcriptions"))
    }

    @Test
    fun perStageOverridesRouteIndependentlyAndFallbackSecrets() {
        val settings = HubBackendSettings(
            backendMode = HubBackendMode.OPENBOT_GATEWAY,
            gatewayWsUrl = "wss://gw.example.ts.net/ws/satellite",
            openAiBaseUrl = "https://shared.example.com/v1",
            perStageOverridesEnabled = true,
            sttStage = StageOverrideChoice.OPENAI_HTTP,
            sttBaseUrlOverride = "https://stt.example.com",
            llmStage = StageOverrideChoice.OPENBOT_GATEWAY,
            ttsStage = StageOverrideChoice.OPENAI_HTTP
        )
        val resolved = StageEndpointResolver.resolve(settings)
        assertTrue(resolved.isGatewayActive)
        assertEquals(BackendProtocol.OPENAI_COMPATIBLE, resolved.stt.protocol)
        assertEquals("https://stt.example.com/v1/audio/transcriptions", resolved.stt.endpointUrl)
        assertEquals(BackendProtocol.OPENBOT_GATEWAY, resolved.llm.protocol)
        assertEquals("wss://gw.example.ts.net/ws/satellite", resolved.llm.endpointUrl)
        assertEquals(BackendProtocol.OPENAI_COMPATIBLE, resolved.tts.protocol)
        assertEquals("https://shared.example.com/v1/audio/speech", resolved.tts.endpointUrl)

        val profile = resolved.toPipelineRoutingProfile()
        assertEquals(ExecutionLocality.REMOTE_BACKEND, profile.stt.locality)
        assertEquals(ExecutionLocality.REMOTE_BACKEND, profile.agent.locality)
        assertTrue(profile.stt.offlineFallbackToLocal)
        assertTrue(profile.tts.offlineFallbackToLocal)

        val vault = InMemorySecretVault(
            mapOf(
                SecretKeys.OPENAI_API_KEY to "shared-key-0001",
                SecretKeys.STT_API_KEY to "stt-only-key-9999"
            )
        )
        assertEquals("stt-only-key-9999", StageEndpointResolver.resolveApiKey(vault, resolved.stt.secretKeySlot))
        assertEquals("shared-key-0001", StageEndpointResolver.resolveApiKey(vault, resolved.tts.secretKeySlot))
    }

    @Test
    fun offlineLocalDisablesAllRemoteStages() {
        val resolved = StageEndpointResolver.resolve(
            HubBackendSettings(
                backendMode = HubBackendMode.OFFLINE_LOCAL,
                gatewayWsUrl = "wss://unused.example.com/ws",
                openAiBaseUrl = "https://unused.example.com/v1"
            )
        )
        assertFalse(resolved.isGatewayActive)
        assertEquals(BackendProtocol.ON_DEVICE, resolved.stt.protocol)
        assertEquals(BackendProtocol.ON_DEVICE, resolved.llm.protocol)
        assertEquals(BackendProtocol.ON_DEVICE, resolved.tts.protocol)
    }
}
