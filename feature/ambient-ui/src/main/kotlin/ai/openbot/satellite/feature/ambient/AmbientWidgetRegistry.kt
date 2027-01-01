package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.ActionControl
import ai.openbot.satellite.core.contracts.AmbientWidgetKind
import ai.openbot.satellite.core.contracts.IntStepperControl
import ai.openbot.satellite.core.contracts.MultiSelectControl
import ai.openbot.satellite.core.contracts.SelectOption
import ai.openbot.satellite.core.contracts.SelectPresentation
import ai.openbot.satellite.core.contracts.SettingControlDescriptor
import ai.openbot.satellite.core.contracts.SingleSelectControl
import ai.openbot.satellite.core.contracts.TextControl
import ai.openbot.satellite.core.contracts.ToggleControl
import ai.openbot.satellite.core.contracts.WidgetSlotConfig

/**
 * Pure-Kotlin declarative blueprint defining a modular carousel widget type,
 * its default configuration, supported widths, multi-instance policy, and
 * per-instance customization schema.
 */
data class AmbientWidgetBlueprint(
    val blueprintId: String,
    val displayName: String,
    val description: String,
    val kind: AmbientWidgetKind,
    val defaultColumnSpan: Int,
    val supportedSpans: IntRange = 1..4,
    val allowMultipleInstances: Boolean = false,
    val defaultRefreshIntervalSec: Int = 0,
    val defaultConfig: Map<String, String> = emptyMap(),
    val settingsSchema: List<SettingControlDescriptor> = emptyList(),
    val availabilityBadge: String? = null
) {
    init {
        require(blueprintId.isNotBlank()) { "blueprintId cannot be blank." }
        require(defaultColumnSpan in supportedSpans) { "defaultColumnSpan must be inside supportedSpans." }
    }

    fun instantiate(slotId: String, overrides: Map<String, String> = emptyMap()): WidgetSlotConfig {
        val merged = linkedMapOf("blueprint" to blueprintId)
        merged.putAll(defaultConfig)
        merged.putAll(overrides)
        return WidgetSlotConfig(
            slotId = slotId,
            kind = kind,
            columnSpan = defaultColumnSpan.coerceIn(1, 4),
            rowSpan = 1,
            refreshIntervalSec = defaultRefreshIntervalSec.coerceAtLeast(0),
            configJson = SlotConfigMap.toJson(merged)
        )
    }

    fun summarizeConfig(slot: WidgetSlotConfig, prefs: AmbientUiPreferences): String {
        val cfg = SlotConfigMap.fromJson(slot.configJson)
        val widthTag = "${slot.columnSpan}c"
        return when (blueprintId) {
            BLUEPRINT_CLOCK -> {
                val mode = if (cfg.getBoolean("use24h", prefs.use24HourClock)) "24h" else "12h"
                val tz = cfg.getString("timezone", "local")
                val style = ClockVisualStyle.fromId(cfg.getString("clockStyle", prefs.clockStyle.id)).label
                "$widthTag • $mode • $style • ${tz.substringAfterLast('/').replace('_', ' ')}"
            }
            BLUEPRINT_WEATHER -> {
                val loc = cfg.getString("location", "Local")
                val unit = cfg.getString("unit", "C").uppercase()
                val preview = if (cfg.getBoolean("showPreviewData", false)) " • Sample" else ""
                "$widthTag • $loc • °$unit$preview"
            }
            BLUEPRINT_LAST_ANSWER -> {
                val ttl = cfg.getInt("ttlSec", prefs.lastAnswerTtlSec)
                val ttlLabel = if (ttl <= 0) "Stay" else "${ttl}s"
                val scale = cfg.getString("textScale", "standard").replaceFirstChar { it.uppercase() }
                "$widthTag • $ttlLabel • $scale"
            }
            BLUEPRINT_TIMERS_AGENDA -> {
                val presets = cfg.getString("presetProfile", "focus")
                val rows = cfg.getInt("agendaRows", 2)
                "$widthTag • ${presets.replaceFirstChar { it.uppercase() }} • $rows rows"
            }
            BLUEPRINT_HEALTH -> {
                val unit = cfg.getString("tempUnit", "C").uppercase()
                val warn = cfg.getInt("warnTempC", 40)
                val metrics = cfg.getStringSet("metrics", DEFAULT_HEALTH_METRICS).size
                "$widthTag • °$unit • Warn $warn° • $metrics tiles"
            }
            BLUEPRINT_QUICK_CONTROLS -> {
                val tiles = cfg.getStringSet("tiles", DEFAULT_QUICK_CONTROL_TILES).size
                "$widthTag • $tiles actions"
            }
            BLUEPRINT_PINBOARD -> {
                val title = cfg.getString("title", "NOTE")
                "$widthTag • $title"
            }
            BLUEPRINT_SMART_HOME -> {
                val room = cfg.getString("room", "Room")
                val entities = cfg.getStringSet("entities", DEFAULT_SMART_HOME_ENTITIES).size
                "$widthTag • $room • $entities tiles"
            }
            else -> "$widthTag • ${settingsSchema.size} options"
        }
    }

    companion object {
        const val BLUEPRINT_CLOCK = "clock"
        const val BLUEPRINT_WEATHER = "weather"
        const val BLUEPRINT_LAST_ANSWER = "last_answer"
        const val BLUEPRINT_TIMERS_AGENDA = "timers_agenda"
        const val BLUEPRINT_HEALTH = "appliance_health"
        const val BLUEPRINT_QUICK_CONTROLS = "quick_controls"
        const val BLUEPRINT_PINBOARD = "pinboard_note"
        const val BLUEPRINT_SMART_HOME = "smart_home"

        val DEFAULT_HEALTH_METRICS = setOf("power", "temp", "tier", "link")
        val DEFAULT_QUICK_CONTROL_TILES = setOf("mic_mute", "night_dim", "tier_cycle", "simulate")
        val DEFAULT_SMART_HOME_ENTITIES = setOf("desk_lamp", "ceiling", "fan", "night_scene")
    }
}

/**
 * Open extensible registry of [AmbientWidgetBlueprint] definitions.
 *
 * Future feature modules (voice, OpenBot gateway, Home Assistant, or user plugins)
 * can call [registerBlueprint] without editing the Customization Drawer renderer.
 */
object AmbientWidgetRegistry {
    private val blueprints = LinkedHashMap<String, AmbientWidgetBlueprint>()

    init {
        registerBuiltIns()
    }

    fun registerBlueprint(blueprint: AmbientWidgetBlueprint) {
        blueprints[blueprint.blueprintId] = blueprint
    }

    fun unregisterBlueprint(blueprintId: String) {
        blueprints.remove(blueprintId)
    }

    fun allBlueprints(): List<AmbientWidgetBlueprint> = blueprints.values.toList()

    fun getBlueprint(blueprintId: String): AmbientWidgetBlueprint? = blueprints[blueprintId]

    fun resolveBlueprintId(slot: WidgetSlotConfig): String {
        val cfg = SlotConfigMap.fromJson(slot.configJson)
        val explicit = cfg.getString("blueprint", "")
        if (explicit.isNotBlank() && blueprints.containsKey(explicit)) {
            return explicit
        }
        return when {
            slot.slotId == AmbientUiDefaults.SLOT_QUICK_CONTROLS ||
                cfg.getString("variant", "") == "quick_controls" -> AmbientWidgetBlueprint.BLUEPRINT_QUICK_CONTROLS
            slot.slotId.startsWith(AmbientWidgetBlueprint.BLUEPRINT_PINBOARD) -> AmbientWidgetBlueprint.BLUEPRINT_PINBOARD
            slot.kind == AmbientWidgetKind.CLOCK -> AmbientWidgetBlueprint.BLUEPRINT_CLOCK
            slot.kind == AmbientWidgetKind.WEATHER -> AmbientWidgetBlueprint.BLUEPRINT_WEATHER
            slot.kind == AmbientWidgetKind.LAST_ANSWER -> AmbientWidgetBlueprint.BLUEPRINT_LAST_ANSWER
            slot.kind == AmbientWidgetKind.CALENDAR -> AmbientWidgetBlueprint.BLUEPRINT_TIMERS_AGENDA
            slot.kind == AmbientWidgetKind.DEVICE_HEALTH -> AmbientWidgetBlueprint.BLUEPRINT_HEALTH
            slot.kind == AmbientWidgetKind.HA_ENTITY_TILES -> AmbientWidgetBlueprint.BLUEPRINT_SMART_HOME
            else -> AmbientWidgetBlueprint.BLUEPRINT_CLOCK
        }
    }

    fun resolveBlueprint(slot: WidgetSlotConfig): AmbientWidgetBlueprint =
        blueprints[resolveBlueprintId(slot)] ?: blueprints.getValue(AmbientWidgetBlueprint.BLUEPRINT_CLOCK)

    fun displayTitle(slot: WidgetSlotConfig): String {
        val cfg = SlotConfigMap.fromJson(slot.configJson)
        val bp = resolveBlueprint(slot)
        return when (bp.blueprintId) {
            AmbientWidgetBlueprint.BLUEPRINT_CLOCK -> {
                val label = cfg.getString("label", "")
                if (label.isNotBlank() && slot.slotId != AmbientUiDefaults.SLOT_CLOCK) "Clock • $label" else bp.displayName
            }
            AmbientWidgetBlueprint.BLUEPRINT_WEATHER -> {
                val loc = cfg.getString("location", "")
                if (loc.isNotBlank() && loc != "Local" && slot.slotId != AmbientUiDefaults.SLOT_WEATHER) "Weather • $loc" else bp.displayName
            }
            AmbientWidgetBlueprint.BLUEPRINT_PINBOARD -> {
                val title = cfg.getString("title", "Pinboard")
                if (title.isNotBlank()) "Note • $title" else bp.displayName
            }
            AmbientWidgetBlueprint.BLUEPRINT_SMART_HOME -> {
                val room = cfg.getString("room", "")
                if (room.isNotBlank() && room != "Room") "Smart Home • $room" else bp.displayName
            }
            else -> bp.displayName
        }
    }

    fun nextUniqueSlotId(blueprintId: String, existingIds: Set<String>): String {
        val base = when (blueprintId) {
            AmbientWidgetBlueprint.BLUEPRINT_HEALTH -> AmbientUiDefaults.SLOT_HEALTH
            AmbientWidgetBlueprint.BLUEPRINT_QUICK_CONTROLS -> AmbientUiDefaults.SLOT_QUICK_CONTROLS
            AmbientWidgetBlueprint.BLUEPRINT_LAST_ANSWER -> AmbientUiDefaults.SLOT_LAST_ANSWER
            AmbientWidgetBlueprint.BLUEPRINT_TIMERS_AGENDA -> AmbientUiDefaults.SLOT_CALENDAR
            AmbientWidgetBlueprint.BLUEPRINT_SMART_HOME -> AmbientUiDefaults.SLOT_SMART_HOME
            else -> blueprintId
        }
        if (base !in existingIds) return base
        var idx = 2
        while ("$base-$idx" in existingIds) idx++
        return "$base-$idx"
    }

    fun resetToBuiltIns() {
        blueprints.clear()
        registerBuiltIns()
    }

    private fun registerBuiltIns() {
        registerBlueprint(
            AmbientWidgetBlueprint(
                blueprintId = AmbientWidgetBlueprint.BLUEPRINT_CLOCK,
                displayName = "Clock & Date",
                description = "Tabular OLED hero clock with optional world timezone & style variants.",
                kind = AmbientWidgetKind.CLOCK,
                defaultColumnSpan = 3,
                supportedSpans = 2..4,
                allowMultipleInstances = true,
                defaultRefreshIntervalSec = 60,
                defaultConfig = mapOf(
                    "label" to "",
                    "use24h" to "true",
                    "clockStyle" to ClockVisualStyle.TYPOGRAPHIC.id,
                    "timezone" to "local",
                    "showWakeFooter" to "true"
                ),
                settingsSchema = listOf(
                    TextControl(
                        key = "label",
                        title = "Header Label",
                        subtitle = "Overrides global room name for this card",
                        defaultValue = "",
                        placeholder = "Desk, Studio, Tokyo...",
                        quickPresets = listOf("ASSISTANT", "DESK", "STUDIO", "BEDROOM")
                    ),
                    ToggleControl(
                        key = "use24h",
                        title = "24-Hour Format",
                        defaultValue = true
                    ),
                    SingleSelectControl(
                        key = "clockStyle",
                        title = "Clock Style",
                        options = ClockVisualStyle.entries.map { SelectOption(it.id, it.label) },
                        defaultOptionId = ClockVisualStyle.TYPOGRAPHIC.id,
                        presentation = SelectPresentation.CHIPS
                    ),
                    SingleSelectControl(
                        key = "timezone",
                        title = "Timezone",
                        options = listOf(
                            SelectOption("local", "Local"),
                            SelectOption("UTC", "UTC"),
                            SelectOption("America/New_York", "NYC"),
                            SelectOption("Europe/London", "London"),
                            SelectOption("Asia/Tokyo", "Tokyo")
                        ),
                        defaultOptionId = "local",
                        presentation = SelectPresentation.CHIPS
                    ),
                    ToggleControl(
                        key = "showWakeFooter",
                        title = "Show Wake Phrase Footer",
                        defaultValue = true
                    )
                )
            )
        )

        registerBlueprint(
            AmbientWidgetBlueprint(
                blueprintId = AmbientWidgetBlueprint.BLUEPRINT_WEATHER,
                displayName = "Weather",
                description = "Current conditions & 3-interval forecast strip (supports local sample mode).",
                kind = AmbientWidgetKind.WEATHER,
                defaultColumnSpan = 2,
                supportedSpans = 2..3,
                allowMultipleInstances = true,
                defaultRefreshIntervalSec = 900,
                defaultConfig = mapOf(
                    "location" to "Local",
                    "unit" to "C",
                    "showForecast" to "true",
                    "showPreviewData" to "false"
                ),
                settingsSchema = listOf(
                    TextControl(
                        key = "location",
                        title = "Location Label",
                        defaultValue = "Local",
                        placeholder = "City or room name",
                        quickPresets = listOf("Local", "Bogotá", "Madrid", "Home")
                    ),
                    SingleSelectControl(
                        key = "unit",
                        title = "Temperature Unit",
                        options = listOf(SelectOption("C", "°C"), SelectOption("F", "°F")),
                        defaultOptionId = "C",
                        presentation = SelectPresentation.CHIPS
                    ),
                    ToggleControl(
                        key = "showForecast",
                        title = "Show 3-Interval Forecast",
                        defaultValue = true
                    ),
                    ToggleControl(
                        key = "showPreviewData",
                        title = "Sample Preview Data",
                        subtitle = "Displays sample conditions until M4 Gateway feed connects",
                        defaultValue = false
                    )
                )
            )
        )

        registerBlueprint(
            AmbientWidgetBlueprint(
                blueprintId = AmbientWidgetBlueprint.BLUEPRINT_LAST_ANSWER,
                displayName = "Last Answer",
                description = "Recent assistant prompt and reply with configurable auto-return TTL.",
                kind = AmbientWidgetKind.LAST_ANSWER,
                defaultColumnSpan = 3,
                supportedSpans = 2..4,
                allowMultipleInstances = false,
                defaultRefreshIntervalSec = 0,
                defaultConfig = mapOf(
                    "ttlSec" to "90",
                    "textScale" to "standard",
                    "showPromptQuote" to "true"
                ),
                settingsSchema = listOf(
                    IntStepperControl(
                        key = "ttlSec",
                        title = "Auto-Return to Clock",
                        min = 0,
                        max = 300,
                        step = 30,
                        unitSuffix = "s",
                        zeroLabel = "Off",
                        defaultValue = 90
                    ),
                    SingleSelectControl(
                        key = "textScale",
                        title = "Reply Text Scale",
                        options = listOf(
                            SelectOption("compact", "Compact"),
                            SelectOption("standard", "Standard"),
                            SelectOption("large", "Large")
                        ),
                        defaultOptionId = "standard",
                        presentation = SelectPresentation.CHIPS
                    ),
                    ToggleControl(
                        key = "showPromptQuote",
                        title = "Show User Prompt Quote",
                        defaultValue = true
                    )
                )
            )
        )

        registerBlueprint(
            AmbientWidgetBlueprint(
                blueprintId = AmbientWidgetBlueprint.BLUEPRINT_TIMERS_AGENDA,
                displayName = "Timers & Agenda",
                description = "Event-driven quick countdown presets and upcoming schedule rows.",
                kind = AmbientWidgetKind.CALENDAR,
                defaultColumnSpan = 2,
                supportedSpans = 2..3,
                allowMultipleInstances = false,
                defaultRefreshIntervalSec = 60,
                defaultConfig = mapOf(
                    "presetProfile" to "focus",
                    "agendaRows" to "2"
                ),
                settingsSchema = listOf(
                    SingleSelectControl(
                        key = "presetProfile",
                        title = "Timer Presets",
                        options = listOf(
                            SelectOption("quick", "1 / 3 / 5m"),
                            SelectOption("focus", "5 / 10 / 25m"),
                            SelectOption("long", "15 / 30 / 60m")
                        ),
                        defaultOptionId = "focus",
                        presentation = SelectPresentation.CHIPS
                    ),
                    IntStepperControl(
                        key = "agendaRows",
                        title = "Visible Agenda Rows",
                        min = 0,
                        max = 2,
                        step = 1,
                        unitSuffix = " rows",
                        zeroLabel = "Timers only",
                        defaultValue = 2
                    )
                )
            )
        )

        registerBlueprint(
            AmbientWidgetBlueprint(
                blueprintId = AmbientWidgetBlueprint.BLUEPRINT_HEALTH,
                displayName = "Appliance Health",
                description = "Live AC/battery, temperature, thermal tier, and service telemetry.",
                kind = AmbientWidgetKind.DEVICE_HEALTH,
                defaultColumnSpan = 2,
                supportedSpans = 2..3,
                allowMultipleInstances = false,
                defaultRefreshIntervalSec = 300,
                defaultConfig = mapOf(
                    "variant" to "appliance_health",
                    "tempUnit" to "C",
                    "warnTempC" to "40",
                    "metrics" to AmbientWidgetBlueprint.DEFAULT_HEALTH_METRICS.joinToString(",")
                ),
                settingsSchema = listOf(
                    SingleSelectControl(
                        key = "tempUnit",
                        title = "Temperature Unit",
                        options = listOf(SelectOption("C", "°C"), SelectOption("F", "°F")),
                        defaultOptionId = "C",
                        presentation = SelectPresentation.CHIPS
                    ),
                    IntStepperControl(
                        key = "warnTempC",
                        title = "Warm Alert Threshold",
                        min = 36,
                        max = 44,
                        step = 1,
                        unitSuffix = "°C",
                        defaultValue = 40
                    ),
                    MultiSelectControl(
                        key = "metrics",
                        title = "Visible Telemetry Tiles",
                        options = listOf(
                            SelectOption("power", "Power"),
                            SelectOption("temp", "Temp"),
                            SelectOption("tier", "Tier"),
                            SelectOption("link", "Voice/Link")
                        ),
                        defaultSelectedIds = AmbientWidgetBlueprint.DEFAULT_HEALTH_METRICS,
                        minSelected = 1
                    )
                )
            )
        )

        registerBlueprint(
            AmbientWidgetBlueprint(
                blueprintId = AmbientWidgetBlueprint.BLUEPRINT_QUICK_CONTROLS,
                displayName = "Quick Controls",
                description = "Configurable hub action tiles (mute, night dim, tier, simulate, drift).",
                kind = AmbientWidgetKind.DEVICE_HEALTH,
                defaultColumnSpan = 2,
                supportedSpans = 2..4,
                allowMultipleInstances = false,
                defaultRefreshIntervalSec = 0,
                defaultConfig = mapOf(
                    "variant" to "quick_controls",
                    "tiles" to AmbientWidgetBlueprint.DEFAULT_QUICK_CONTROL_TILES.joinToString(",")
                ),
                settingsSchema = listOf(
                    MultiSelectControl(
                        key = "tiles",
                        title = "Included Action Tiles",
                        subtitle = "Select 2 to 6 controls for this card",
                        options = listOf(
                            SelectOption("mic_mute", "Mic Mute"),
                            SelectOption("night_dim", "Night Dim"),
                            SelectOption("sound_fx", "Sound FX"),
                            SelectOption("tier_cycle", "Visual Tier"),
                            SelectOption("simulate", "Simulate"),
                            SelectOption("wake_swap", "Wake Phrase"),
                            SelectOption("step_drift", "Step Drift")
                        ),
                        defaultSelectedIds = AmbientWidgetBlueprint.DEFAULT_QUICK_CONTROL_TILES,
                        minSelected = 1
                    ),
                    ActionControl(
                        key = "open_customize",
                        title = "Customize Drawer",
                        buttonLabel = "Open",
                        actionId = "open_customize"
                    )
                )
            )
        )

        registerBlueprint(
            AmbientWidgetBlueprint(
                blueprintId = AmbientWidgetBlueprint.BLUEPRINT_PINBOARD,
                displayName = "Status Pinboard",
                description = "Multi-instance pinned text note, reminder, or room status card.",
                kind = AmbientWidgetKind.LAST_ANSWER,
                defaultColumnSpan = 2,
                supportedSpans = 1..4,
                allowMultipleInstances = true,
                defaultRefreshIntervalSec = 0,
                defaultConfig = mapOf(
                    "title" to "PINBOARD",
                    "badge" to "Pinned",
                    "body" to "Focus hours until 17:00. Keep charger ventilated.",
                    "accentBorder" to "false"
                ),
                settingsSchema = listOf(
                    TextControl(
                        key = "title",
                        title = "Card Eyebrow Title",
                        defaultValue = "PINBOARD",
                        quickPresets = listOf("PINBOARD", "FOCUS", "REMINDER", "GUEST WIFI")
                    ),
                    TextControl(
                        key = "badge",
                        title = "Badge Label",
                        defaultValue = "Pinned",
                        quickPresets = listOf("Pinned", "Today", "Info", "Room")
                    ),
                    TextControl(
                        key = "body",
                        title = "Note Message",
                        defaultValue = "Focus hours until 17:00. Keep charger ventilated.",
                        maxLength = 140,
                        quickPresets = listOf(
                            "Focus hours until 17:00.",
                            "Standby hub — say Okay Nabu.",
                            "Quiet hours start at 23:00."
                        )
                    ),
                    ToggleControl(
                        key = "accentBorder",
                        title = "Highlight Top Border",
                        defaultValue = false
                    )
                )
            )
        )

        registerBlueprint(
            AmbientWidgetBlueprint(
                blueprintId = AmbientWidgetBlueprint.BLUEPRINT_SMART_HOME,
                displayName = "Smart Home Tiles",
                description = "Live Home Assistant entity tiles & quick-tap service toggles (optional M5).",
                kind = AmbientWidgetKind.HA_ENTITY_TILES,
                defaultColumnSpan = 2,
                supportedSpans = 2..3,
                allowMultipleInstances = true,
                defaultRefreshIntervalSec = 0,
                availabilityBadge = "HA M5",
                defaultConfig = mapOf(
                    "room" to "Room",
                    "entities" to AmbientWidgetBlueprint.DEFAULT_SMART_HOME_ENTITIES.joinToString(","),
                    "customEntities" to ""
                ),
                settingsSchema = listOf(
                    TextControl(
                        key = "room",
                        title = "Room Name",
                        defaultValue = "Room",
                        quickPresets = listOf("Room", "Desk", "Living", "Bedroom")
                    ),
                    TextControl(
                        key = "customEntities",
                        title = "Custom HA Entity IDs (CSV)",
                        subtitle = "Optional entity_ids (e.g. light.desk,switch.fan)",
                        defaultValue = "",
                        placeholder = "light.desk,light.room,switch.fan",
                        maxLength = 160
                    ),
                    MultiSelectControl(
                        key = "entities",
                        title = "Pinned Entities",
                        options = listOf(
                            SelectOption("desk_lamp", "Desk Lamp"),
                            SelectOption("ceiling", "Ceiling"),
                            SelectOption("fan", "Fan"),
                            SelectOption("night_scene", "Night Scene"),
                            SelectOption("purifier", "Purifier"),
                            SelectOption("blinds", "Blinds")
                        ),
                        defaultSelectedIds = AmbientWidgetBlueprint.DEFAULT_SMART_HOME_ENTITIES,
                        minSelected = 1
                    )
                )
            )
        )
    }
}
