package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.AmbientWidgetController
import ai.openbot.satellite.core.contracts.AmbientWidgetKind
import ai.openbot.satellite.core.contracts.WidgetSlotConfig

/**
 * Default modular OLED/LCD idle grid layout.
 * Concrete Canvas/View renderers and burn-in pixel-shifters land in Milestone M2.
 */
object AmbientUiDefaults {
    fun defaultSlots(): List<WidgetSlotConfig> = listOf(
        WidgetSlotConfig("clock", AmbientWidgetKind.CLOCK, columnSpan = 2, rowSpan = 1, refreshIntervalSec = 60),
        WidgetSlotConfig("weather", AmbientWidgetKind.WEATHER, columnSpan = 2, rowSpan = 1, refreshIntervalSec = 900),
        WidgetSlotConfig("last-answer", AmbientWidgetKind.LAST_ANSWER, columnSpan = 4, rowSpan = 1, refreshIntervalSec = 0),
        WidgetSlotConfig("health", AmbientWidgetKind.DEVICE_HEALTH, columnSpan = 4, rowSpan = 1, refreshIntervalSec = 300)
    )
}

interface AmbientSurfaceHost {
    val controller: AmbientWidgetController
}
