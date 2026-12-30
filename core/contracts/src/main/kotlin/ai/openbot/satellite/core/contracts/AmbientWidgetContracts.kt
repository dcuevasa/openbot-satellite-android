package ai.openbot.satellite.core.contracts

enum class AmbientWidgetKind {
    CLOCK,
    WEATHER,
    CALENDAR,
    HA_ENTITY_TILES,
    LAST_ANSWER,
    DEVICE_HEALTH
}

data class WidgetSlotConfig(
    val slotId: String,
    val kind: AmbientWidgetKind,
    val columnSpan: Int,
    val rowSpan: Int,
    val refreshIntervalSec: Int,
    val configJson: String = "{}"
) {
    init {
        require(slotId.isNotBlank()) { "slotId cannot be blank." }
        require(columnSpan in 1..4) { "columnSpan must be in 1..4." }
        require(rowSpan in 1..4) { "rowSpan must be in 1..4." }
        require(refreshIntervalSec >= 0) { "refreshIntervalSec cannot be negative." }
    }
}

interface AmbientWidgetController {
    fun renderLayout(slots: List<WidgetSlotConfig>)
    fun updateSessionState(state: AssistantSessionState, displayText: String? = null)
    fun applyVisualTuning(config: VisualTuningConfig)
}
