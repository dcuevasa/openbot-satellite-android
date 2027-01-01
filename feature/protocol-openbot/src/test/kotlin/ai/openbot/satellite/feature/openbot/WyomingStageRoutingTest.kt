package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.BackendProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class WyomingStageRoutingTest {
    private val settings = HubBackendSettings(
        perStageOverridesEnabled = true,
        sttStage = StageOverrideChoice.WYOMING_TCP,
        ttsStage = StageOverrideChoice.WYOMING_TCP
    )

    @Test
    fun wyomingStagesRequireHomeAssistantModeAndEndpoint() {
        val on = StageEndpointResolver.resolve(settings, true, "stt:10300", "tts:10200")
        assertEquals(BackendProtocol.WYOMING, on.stt.protocol)
        assertEquals(BackendProtocol.WYOMING, on.tts.protocol)

        val off = StageEndpointResolver.resolve(settings, false, "stt:10300", "tts:10200")
        assertNotEquals(BackendProtocol.WYOMING, off.stt.protocol)
        assertNotEquals(BackendProtocol.WYOMING, off.tts.protocol)
    }
}
