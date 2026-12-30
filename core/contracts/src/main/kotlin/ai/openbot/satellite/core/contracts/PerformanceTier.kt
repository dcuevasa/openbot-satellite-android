package ai.openbot.satellite.core.contracts

enum class DisplayPanelType {
    OLED,
    LCD
}

enum class PerformanceTier {
    TIER_0_ULTRA_LIGHT,
    TIER_1_BALANCED,
    TIER_2_HIGH_CRAFT
}

/**
 * Per-device visual and burn-in mitigation profile.
 *
 * Invariant: [idleFrameRateHz] is always 0. Idle surfaces redraw strictly on
 * discrete clock/sensor/widget ticks rather than running a continuous render loop.
 */
data class VisualTuningConfig(
    val tier: PerformanceTier,
    val panelType: DisplayPanelType,
    val idleFrameRateHz: Int = 0,
    val activeAnimationFps: Int,
    val trueBlackBackground: Boolean,
    val pixelShiftAmplitudePx: Int,
    val pixelShiftIntervalSec: Int,
    val quadrantShiftIntervalMin: Int,
    val enableGlowAndParticles: Boolean,
    val lcdIdleBacklightFloor: Float
) {
    init {
        require(idleFrameRateHz == 0) { "Idle surface must remain event-driven (0 Hz)." }
        require(activeAnimationFps in 1..120) { "activeAnimationFps must be in 1..120." }
        require(pixelShiftAmplitudePx >= 0) { "pixelShiftAmplitudePx cannot be negative." }
        require(pixelShiftIntervalSec > 0) { "pixelShiftIntervalSec must be positive." }
        require(quadrantShiftIntervalMin > 0) { "quadrantShiftIntervalMin must be positive." }
        require(lcdIdleBacklightFloor in 0.005f..1.0f) { "lcdIdleBacklightFloor must be in 0.005..1.0." }
    }

    companion object {
        fun forTier(
            tier: PerformanceTier,
            panelType: DisplayPanelType = DisplayPanelType.OLED
        ): VisualTuningConfig {
            val isOled = panelType == DisplayPanelType.OLED
            return when (tier) {
                PerformanceTier.TIER_0_ULTRA_LIGHT -> VisualTuningConfig(
                    tier = tier,
                    panelType = panelType,
                    idleFrameRateHz = 0,
                    activeAnimationFps = 15,
                    trueBlackBackground = isOled,
                    pixelShiftAmplitudePx = if (isOled) 4 else 0,
                    pixelShiftIntervalSec = 60,
                    quadrantShiftIntervalMin = 15,
                    enableGlowAndParticles = false,
                    lcdIdleBacklightFloor = 0.015f
                )

                PerformanceTier.TIER_1_BALANCED -> VisualTuningConfig(
                    tier = tier,
                    panelType = panelType,
                    idleFrameRateHz = 0,
                    activeAnimationFps = 30,
                    trueBlackBackground = isOled,
                    pixelShiftAmplitudePx = if (isOled) 6 else 0,
                    pixelShiftIntervalSec = 60,
                    quadrantShiftIntervalMin = 15,
                    enableGlowAndParticles = false,
                    lcdIdleBacklightFloor = 0.02f
                )

                PerformanceTier.TIER_2_HIGH_CRAFT -> VisualTuningConfig(
                    tier = tier,
                    panelType = panelType,
                    idleFrameRateHz = 0,
                    activeAnimationFps = 60,
                    trueBlackBackground = isOled,
                    pixelShiftAmplitudePx = if (isOled) 8 else 0,
                    pixelShiftIntervalSec = 45,
                    quadrantShiftIntervalMin = 12,
                    enableGlowAndParticles = true,
                    lcdIdleBacklightFloor = 0.025f
                )
            }
        }
    }
}
