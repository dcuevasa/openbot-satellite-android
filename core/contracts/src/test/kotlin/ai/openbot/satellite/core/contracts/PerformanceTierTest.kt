package ai.openbot.satellite.core.contracts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceTierTest {

    @Test
    fun allTiersKeepIdleFrameRateAtZero() {
        for (tier in PerformanceTier.entries) {
            for (panel in DisplayPanelType.entries) {
                val cfg = VisualTuningConfig.forTier(tier, panel)
                assertEquals("Idle FPS must stay 0 Hz for $tier/$panel", 0, cfg.idleFrameRateHz)
            }
        }
    }

    @Test
    fun oledEnablesTrueBlackAndPixelShiftWhileLcdDisablesShift() {
        val oled = VisualTuningConfig.forTier(PerformanceTier.TIER_1_BALANCED, DisplayPanelType.OLED)
        assertTrue(oled.trueBlackBackground)
        assertTrue(oled.pixelShiftAmplitudePx > 0)
        assertEquals(30, oled.activeAnimationFps)

        val lcd = VisualTuningConfig.forTier(PerformanceTier.TIER_1_BALANCED, DisplayPanelType.LCD)
        assertFalse(lcd.trueBlackBackground)
        assertEquals(0, lcd.pixelShiftAmplitudePx)
        assertTrue(lcd.lcdIdleBacklightFloor in 0.01f..0.05f)
    }

    @Test
    fun highCraftTierEnablesGlowAndSixtyFps() {
        val cfg = VisualTuningConfig.forTier(PerformanceTier.TIER_2_HIGH_CRAFT, DisplayPanelType.OLED)
        assertEquals(60, cfg.activeAnimationFps)
        assertTrue(cfg.enableGlowAndParticles)
    }

    @Test
    fun remoteStageRequiresNetworkProtocolAndEndpoint() {
        val valid = StageBackendConfig(
            locality = ExecutionLocality.REMOTE_BACKEND,
            protocol = BackendProtocol.WYOMING,
            endpointUri = "tcp://100.64.0.10:10300"
        )
        assertEquals(BackendProtocol.WYOMING, valid.protocol)
    }

    @Test(expected = IllegalArgumentException::class)
    fun remoteStageRejectsBlankEndpoint() {
        StageBackendConfig(
            locality = ExecutionLocality.REMOTE_BACKEND,
            protocol = BackendProtocol.OPENAI_COMPATIBLE,
            endpointUri = "   "
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun onDeviceStageRejectsRemoteProtocol() {
        StageBackendConfig(
            locality = ExecutionLocality.ON_DEVICE,
            protocol = BackendProtocol.HA_ASSIST,
            endpointUri = "ws://ha.local:8123/api/websocket"
        )
    }

    @Test
    fun widgetSlotAcceptsValidGridDimensions() {
        val slot = WidgetSlotConfig(
            slotId = "clock-main",
            kind = AmbientWidgetKind.CLOCK,
            columnSpan = 2,
            rowSpan = 1,
            refreshIntervalSec = 60
        )
        assertEquals(AmbientWidgetKind.CLOCK, slot.kind)
    }

    @Test
    fun visualTuningDefaultsToOledTrueBlack() {
        val cfg = VisualTuningConfig.forTier(PerformanceTier.TIER_1_BALANCED)
        assertEquals(DisplayPanelType.OLED, cfg.panelType)
        assertTrue(cfg.trueBlackBackground)
    }

    @Test
    fun pipelineRoutingDefaultsToOkayNabuVadAndOpenBotGateway() {
        val profile = PipelineRoutingProfile()
        assertEquals(BundledWakeWord.OKAY_NABU.modelId, profile.wakeWord.modelOrVoiceId)
        assertEquals(WakeWordPolicy.SPEECH_GATE_VAD_MODEL_ID, profile.vad.modelOrVoiceId)
        assertEquals(BackendProtocol.OPENBOT_GATEWAY, profile.agent.protocol)
        assertEquals(BundledWakeWord.HEY_JARVIS, WakeWordPolicy.GOOGLE_HOME_SAFE_ALTERNATIVE)
    }

    @Test
    fun wakeWordPolicyAcceptsBundledAndRejectsMainstreamTriggers() {
        assertTrue(WakeWordPolicy.isAllowedBundledTrigger("Okay Nabu"))
        assertTrue(WakeWordPolicy.isAllowedBundledTrigger("Hey Jarvis"))
        assertFalse(WakeWordPolicy.isAllowedBundledTrigger("Alexa"))
        assertFalse(WakeWordPolicy.isAllowedBundledTrigger("Echo"))
        assertFalse(WakeWordPolicy.isAllowedBundledTrigger("Hey Google"))
        assertFalse(WakeWordPolicy.isAllowedBundledTrigger("Okay Google"))
        assertFalse(WakeWordPolicy.isAllowedBundledTrigger("OK   Google"))
        assertFalse(WakeWordPolicy.isAllowedBundledTrigger("Hey Siri"))
        assertFalse(WakeWordPolicy.isAllowedBundledTrigger("   "))
    }
}
