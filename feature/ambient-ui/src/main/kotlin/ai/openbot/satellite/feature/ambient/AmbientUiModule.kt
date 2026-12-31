package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.AmbientWidgetController
import ai.openbot.satellite.core.contracts.AmbientWidgetKind
import ai.openbot.satellite.core.contracts.WidgetSlotConfig

/**
 * Default modular OLED/LCD landscape carousel deck (Milestone 2).
 */
object AmbientUiDefaults {
    const val SLOT_SETUP: String = "setup-readiness"
    const val SLOT_CLOCK: String = "clock"
    const val SLOT_WEATHER: String = "weather"
    const val SLOT_LAST_ANSWER: String = "last-answer"
    const val SLOT_CALENDAR: String = "calendar"
    const val SLOT_HEALTH: String = "health"
    const val SLOT_QUICK_CONTROLS: String = "quick-controls"
    const val SLOT_SMART_HOME: String = "smart-home"

    fun defaultDeckItems(): List<DeckItemState> = listOf(
        DeckItemState(
            slot = WidgetSlotConfig(
                slotId = SLOT_CLOCK,
                kind = AmbientWidgetKind.CLOCK,
                columnSpan = 3,
                rowSpan = 1,
                refreshIntervalSec = 60
            ),
            enabled = true
        ),
        DeckItemState(
            slot = WidgetSlotConfig(
                slotId = SLOT_WEATHER,
                kind = AmbientWidgetKind.WEATHER,
                columnSpan = 2,
                rowSpan = 1,
                refreshIntervalSec = 900
            ),
            enabled = true
        ),
        DeckItemState(
            slot = WidgetSlotConfig(
                slotId = SLOT_LAST_ANSWER,
                kind = AmbientWidgetKind.LAST_ANSWER,
                columnSpan = 3,
                rowSpan = 1,
                refreshIntervalSec = 0
            ),
            enabled = true
        ),
        DeckItemState(
            slot = WidgetSlotConfig(
                slotId = SLOT_CALENDAR,
                kind = AmbientWidgetKind.CALENDAR,
                columnSpan = 2,
                rowSpan = 1,
                refreshIntervalSec = 60
            ),
            enabled = true
        ),
        DeckItemState(
            slot = WidgetSlotConfig(
                slotId = SLOT_HEALTH,
                kind = AmbientWidgetKind.DEVICE_HEALTH,
                columnSpan = 2,
                rowSpan = 1,
                refreshIntervalSec = 300,
                configJson = """{"variant":"appliance_health"}"""
            ),
            enabled = true
        ),
        DeckItemState(
            slot = WidgetSlotConfig(
                slotId = SLOT_QUICK_CONTROLS,
                kind = AmbientWidgetKind.DEVICE_HEALTH,
                columnSpan = 2,
                rowSpan = 1,
                refreshIntervalSec = 0,
                configJson = """{"variant":"quick_controls"}"""
            ),
            enabled = true
        ),
        DeckItemState(
            slot = WidgetSlotConfig(
                slotId = SLOT_SMART_HOME,
                kind = AmbientWidgetKind.HA_ENTITY_TILES,
                columnSpan = 2,
                rowSpan = 1,
                refreshIntervalSec = 0
            ),
            enabled = false
        )
    )

    fun defaultSlots(): List<WidgetSlotConfig> =
        defaultDeckItems().filter { it.enabled }.map { it.slot }

    fun displayTitle(slot: WidgetSlotConfig): String =
        AmbientWidgetRegistry.displayTitle(slot)
}

interface AmbientSurfaceHost {
    val controller: AmbientWidgetController
}
