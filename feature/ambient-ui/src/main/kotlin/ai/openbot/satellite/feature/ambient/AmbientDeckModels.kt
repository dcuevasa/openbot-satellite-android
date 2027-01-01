package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.AmbientWidgetKind
import ai.openbot.satellite.core.contracts.DisplayPanelType
import ai.openbot.satellite.core.contracts.GatewayLinkState
import ai.openbot.satellite.core.contracts.GatewayPinboardPayload
import ai.openbot.satellite.core.contracts.HaEntityTileState
import ai.openbot.satellite.core.contracts.HaIntegrationLinkState
import ai.openbot.satellite.core.contracts.PerformanceTier
import ai.openbot.satellite.core.contracts.WidgetSlotConfig
import android.content.Context

enum class ClockVisualStyle(val id: String, val label: String) {
    TYPOGRAPHIC("typographic", "Typographic"),
    SPLIT_MINIMAL("split_minimal", "Split"),
    PRECISION_ARC("precision_arc", "Arc");

    companion object {
        fun fromId(id: String?): ClockVisualStyle =
            entries.firstOrNull { it.id == id } ?: TYPOGRAPHIC
    }
}

enum class NightDimPolicy(val id: String, val label: String) {
    AUTO("auto", "Auto (Sensor + 23:00–06:30)"),
    ALWAYS_DIM("always_dim", "Always Dim"),
    OFF("off", "Off");

    companion object {
        fun fromId(id: String?): NightDimPolicy =
            entries.firstOrNull { it.id == id } ?: AUTO
    }
}

enum class OrbitAmbientState {
    IDLE,
    WAKE_DETECTED,
    LISTENING,
    THINKING,
    SPEAKING,
    ANNOUNCING,
    ERROR_TRANSIENT,
    OFFLINE_DEGRADED
}

data class DeckItemState(
    val slot: WidgetSlotConfig,
    val enabled: Boolean = true
)

/**
 * Runtime data snapshot pushed into every polymorphic widget card on bind/refresh.
 */
data class OrbitWidgetRuntimeSnapshot(
    val prefs: AmbientUiPreferences,
    val setupFeed: SetupReadinessFeed = SetupReadinessFeed(),
    val healthFeed: ApplianceHealthFeed = ApplianceHealthFeed(),
    val weatherFeed: WeatherFeed = WeatherFeed(),
    val agendaFeed: List<AgendaItemFeed> = emptyList(),
    val hasLiveAgendaFeed: Boolean = false,
    val pinboardOverrides: Map<String, GatewayPinboardPayload> = emptyMap(),
    val lastAnswerFeed: LastAnswerFeed = LastAnswerFeed(),
    val activeTimerSummary: String = "No active timers",
    val isNightDimActive: Boolean = false,
    val nowMs: Long = System.currentTimeMillis(),
    val haLinkState: HaIntegrationLinkState = HaIntegrationLinkState.DISABLED,
    val haEntities: Map<String, HaEntityTileState> = emptyMap()
)

data class AmbientUiPreferences(
    val deckItems: List<DeckItemState> = AmbientUiDefaults.defaultDeckItems(),
    val preferredTier: PerformanceTier = PerformanceTier.TIER_1_BALANCED,
    val autoTierEnabled: Boolean = false,
    val panelType: DisplayPanelType = DisplayPanelType.OLED,
    val accentPreset: AccentPreset = AccentPreset.DEFAULT,
    val burnInDriftEnabled: Boolean = true,
    val driftAmplitudeOverridePx: Int = 0,
    val paginationStyle: PaginationMotionStyle = PaginationMotionStyle.AUTO_BY_TIER,
    val nightDimPolicy: NightDimPolicy = NightDimPolicy.AUTO,
    val warmAmberNightNumerals: Boolean = false,
    val soundEffectsEnabled: Boolean = true,
    val soundTheme: OrbitSoundTheme = OrbitSoundTheme.DEFAULT,
    val soundVolumePercent: Int = 60,
    val soundCategories: Set<String> = DEFAULT_SOUND_CATEGORIES,
    val nightSoundPolicy: NightSoundPolicy = NightSoundPolicy.ATTENUATE,
    val showDemoTrigger: Boolean = true,
    val visibleTopRailItems: Set<String> = DEFAULT_TOP_RAIL_ITEMS,
    val isMicMuted: Boolean = false,
    val use24HourClock: Boolean = true,
    val clockStyle: ClockVisualStyle = ClockVisualStyle.TYPOGRAPHIC,
    val lastAnswerTtlSec: Int = 90,
    val autoReturnToClock: Boolean = true,
    val roomLabel: String = "ASSISTANT",
    val activeWakePhrase: String = "Okay Nabu",
    val explicitDeckCustomized: Boolean = false,
    val moduleSettings: Map<String, String> = emptyMap()
) {
    fun normalized(): AmbientUiPreferences {
        val seenIds = mutableSetOf<String>()
        val cleaned = deckItems.filter { item ->
            seenIds.add(item.slot.slotId)
        }.toMutableList()
        if (!explicitDeckCustomized) {
            val defaults = AmbientUiDefaults.defaultDeckItems()
            for (def in defaults) {
                if (def.slot.slotId !in seenIds) {
                    cleaned.add(def)
                    seenIds.add(def.slot.slotId)
                }
            }
        }
        val finalDeck = if (cleaned.isEmpty()) {
            AmbientUiDefaults.defaultDeckItems()
        } else if (cleaned.none { it.enabled }) {
            val firstId = cleaned.first().slot.slotId
            cleaned.map { item ->
                if (item.slot.slotId == firstId) item.copy(enabled = true) else item
            }
        } else {
            cleaned
        }
        val clampedTtl = lastAnswerTtlSec.coerceIn(0, 300)
        val clampedDriftOverride = if (driftAmplitudeOverridePx <= 0) 0 else driftAmplitudeOverridePx.coerceIn(2, 12)
        val cleanRail = if (visibleTopRailItems.isEmpty()) setOf("alerts") else visibleTopRailItems
        val clampedSoundVolume = soundVolumePercent.coerceIn(10, 100)
        val cleanSoundCategories = if (soundCategories.isEmpty()) setOf("voice") else soundCategories
        return copy(
            deckItems = finalDeck,
            lastAnswerTtlSec = clampedTtl,
            driftAmplitudeOverridePx = clampedDriftOverride,
            visibleTopRailItems = cleanRail,
            soundVolumePercent = clampedSoundVolume,
            soundCategories = cleanSoundCategories
        )
    }

    fun enabledSlots(): List<WidgetSlotConfig> =
        normalized().deckItems.filter { it.enabled }.map { it.slot }

    fun moveSlot(slotId: String, delta: Int): AmbientUiPreferences {
        val list = normalized().deckItems.toMutableList()
        val index = list.indexOfFirst { it.slot.slotId == slotId }
        if (index == -1) return this
        val target = (index + delta).coerceIn(0, list.lastIndex)
        if (target == index) return this
        val item = list.removeAt(index)
        list.add(target, item)
        return copy(deckItems = list).normalized()
    }

    fun setSlotEnabled(slotId: String, enabled: Boolean): AmbientUiPreferences {
        val list = normalized().deckItems.toMutableList()
        if (!enabled && list.count { it.enabled } <= 1) {
            return this
        }
        val updated = list.map { item ->
            if (item.slot.slotId == slotId) item.copy(enabled = enabled) else item
        }
        return copy(deckItems = updated).normalized()
    }

    fun updateSlotConfig(slotId: String, key: String, value: String): AmbientUiPreferences {
        var changedClockGlobal = false
        val updated = normalized().deckItems.map { item ->
            if (item.slot.slotId == slotId) {
                val nextJson = SlotConfigMap.fromJson(item.slot.configJson).withValue(key, value).toJson()
                if (slotId == AmbientUiDefaults.SLOT_CLOCK && (key == "use24h" || key == "clockStyle")) {
                    changedClockGlobal = true
                }
                item.copy(slot = item.slot.copy(configJson = nextJson))
            } else {
                item
            }
        }
        var nextPrefs = copy(deckItems = updated)
        if (changedClockGlobal) {
            if (key == "use24h") nextPrefs = nextPrefs.copy(use24HourClock = value.toBooleanStrictOrNull() ?: nextPrefs.use24HourClock)
            if (key == "clockStyle") nextPrefs = nextPrefs.copy(clockStyle = ClockVisualStyle.fromId(value))
        }
        if (slotId == AmbientUiDefaults.SLOT_LAST_ANSWER && key == "ttlSec") {
            val ttl = value.toIntOrNull()?.coerceIn(0, 300) ?: nextPrefs.lastAnswerTtlSec
            nextPrefs = nextPrefs.copy(lastAnswerTtlSec = ttl, autoReturnToClock = ttl > 0)
        }
        return nextPrefs.normalized()
    }

    fun updateSlotColumnSpan(slotId: String, span: Int): AmbientUiPreferences {
        val clamped = span.coerceIn(1, 4)
        val updated = normalized().deckItems.map { item ->
            if (item.slot.slotId == slotId) {
                item.copy(slot = item.slot.copy(columnSpan = clamped))
            } else {
                item
            }
        }
        return copy(deckItems = updated).normalized()
    }

    fun resetSlotConfig(slotId: String): AmbientUiPreferences {
        val updated = normalized().deckItems.map { item ->
            if (item.slot.slotId == slotId) {
                val bp = AmbientWidgetRegistry.resolveBlueprint(item.slot)
                item.copy(slot = bp.instantiate(slotId))
            } else {
                item
            }
        }
        return copy(deckItems = updated).normalized()
    }

    fun addSlotInstance(
        blueprint: AmbientWidgetBlueprint,
        overrides: Map<String, String> = emptyMap(),
        afterSlotId: String? = null
    ): Pair<AmbientUiPreferences, String> {
        val list = normalized().deckItems.toMutableList()
        if (!blueprint.allowMultipleInstances) {
            val existingIdx = list.indexOfFirst { AmbientWidgetRegistry.resolveBlueprintId(it.slot) == blueprint.blueprintId }
            if (existingIdx >= 0) {
                val existing = list[existingIdx]
                list[existingIdx] = existing.copy(enabled = true)
                return copy(deckItems = list).normalized() to existing.slot.slotId
            }
        }
        val newSlotId = AmbientWidgetRegistry.nextUniqueSlotId(
            blueprint.blueprintId,
            list.map { it.slot.slotId }.toSet()
        )
        val newItem = DeckItemState(slot = blueprint.instantiate(newSlotId, overrides), enabled = true)
        val insertIdx = if (afterSlotId != null) {
            val found = list.indexOfFirst { it.slot.slotId == afterSlotId }
            if (found >= 0) found + 1 else list.size
        } else {
            list.size
        }
        list.add(insertIdx, newItem)
        return copy(deckItems = list, explicitDeckCustomized = true).normalized() to newSlotId
    }

    fun duplicateSlotInstance(slotId: String): Pair<AmbientUiPreferences, String?> {
        val current = normalized().deckItems
        val source = current.firstOrNull { it.slot.slotId == slotId } ?: return this to null
        val bp = AmbientWidgetRegistry.resolveBlueprint(source.slot)
        if (!bp.allowMultipleInstances) return this to null
        val srcCfg = SlotConfigMap.fromJson(source.slot.configJson).asMap().toMutableMap()
        srcCfg.remove("blueprint")
        val (next, createdId) = addSlotInstance(bp, overrides = srcCfg, afterSlotId = slotId)
        return next.updateSlotColumnSpan(createdId, source.slot.columnSpan) to createdId
    }

    fun removeSlotInstance(slotId: String): AmbientUiPreferences {
        val list = normalized().deckItems.toMutableList()
        if (list.size <= 1) return this
        val target = list.firstOrNull { it.slot.slotId == slotId } ?: return this
        if (target.enabled && list.count { it.enabled } <= 1) return this
        list.removeAll { it.slot.slotId == slotId }
        return copy(deckItems = list, explicitDeckCustomized = true).normalized()
    }

    fun withOrderedSlots(slots: List<WidgetSlotConfig>): AmbientUiPreferences {
        if (slots.isEmpty()) return this
        val existingById = normalized().deckItems.associateBy { it.slot.slotId }
        val result = mutableListOf<DeckItemState>()
        val used = mutableSetOf<String>()
        for (slot in slots) {
            if (used.add(slot.slotId)) {
                result.add(DeckItemState(slot = slot, enabled = true))
            }
        }
        for ((id, item) in existingById) {
            if (id !in used) {
                result.add(item.copy(enabled = false))
            }
        }
        return copy(deckItems = result).normalized()
    }

    fun toControlValueMap(): Map<String, String> {
        val map = linkedMapOf<String, String>()
        map.putAll(moduleSettings)
        map["accentPreset"] = accentPreset.id
        map["paginationStyle"] = paginationStyle.id
        map["panelType"] = panelType.name
        map["nightDimPolicy"] = nightDimPolicy.id
        map["warmAmberNightNumerals"] = warmAmberNightNumerals.toString()
        map["soundEffectsEnabled"] = soundEffectsEnabled.toString()
        map["soundTheme"] = soundTheme.id
        map["soundVolumePercent"] = soundVolumePercent.toString()
        map["soundCategories"] = soundCategories.joinToString(",")
        map["nightSoundPolicy"] = nightSoundPolicy.id
        val effectiveRail = visibleTopRailItems.toMutableSet().apply {
            if (showDemoTrigger) add("simulate") else remove("simulate")
        }
        map["visibleTopRailItems"] = effectiveRail.joinToString(",")
        map["preferredTier"] = preferredTier.name
        map["burnInDriftEnabled"] = burnInDriftEnabled.toString()
        map["driftAmplitudeOverridePx"] = driftAmplitudeOverridePx.toString()
        map["roomLabel"] = roomLabel
        map["activeWakePhrase"] = activeWakePhrase
        map["isMicMuted"] = isMicMuted.toString()
        map["showDemoTrigger"] = showDemoTrigger.toString()
        return map
    }

    fun withControlValue(key: String, value: String): AmbientUiPreferences {
        return when (key) {
            "accentPreset" -> copy(accentPreset = AccentPreset.fromId(value))
            "paginationStyle" -> copy(paginationStyle = PaginationMotionStyle.fromId(value))
            "panelType" -> copy(panelType = DisplayPanelType.entries.firstOrNull { it.name == value } ?: panelType)
            "nightDimPolicy" -> copy(nightDimPolicy = NightDimPolicy.fromId(value))
            "warmAmberNightNumerals" -> copy(warmAmberNightNumerals = value.toBooleanStrictOrNull() ?: warmAmberNightNumerals)
            "soundEffectsEnabled" -> copy(soundEffectsEnabled = value.toBooleanStrictOrNull() ?: soundEffectsEnabled)
            "soundTheme" -> copy(soundTheme = OrbitSoundTheme.fromId(value))
            "soundVolumePercent" -> copy(soundVolumePercent = value.toIntOrNull() ?: soundVolumePercent)
            "soundCategories" -> {
                val parsed = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                copy(soundCategories = parsed)
            }
            "nightSoundPolicy" -> copy(nightSoundPolicy = NightSoundPolicy.fromId(value))
            "visibleTopRailItems" -> {
                val parsed = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                copy(visibleTopRailItems = parsed, showDemoTrigger = "simulate" in parsed)
            }
            "showDemoTrigger" -> {
                val show = value.toBooleanStrictOrNull() ?: showDemoTrigger
                val rail = visibleTopRailItems.toMutableSet().apply {
                    if (show) add("simulate") else remove("simulate")
                }
                copy(showDemoTrigger = show, visibleTopRailItems = rail)
            }
            "preferredTier" -> copy(
                preferredTier = PerformanceTier.entries.firstOrNull { it.name == value } ?: preferredTier,
                autoTierEnabled = false
            )
            "burnInDriftEnabled" -> copy(burnInDriftEnabled = value.toBooleanStrictOrNull() ?: burnInDriftEnabled)
            "driftAmplitudeOverridePx" -> copy(driftAmplitudeOverridePx = value.toIntOrNull() ?: driftAmplitudeOverridePx)
            "roomLabel" -> copy(roomLabel = value.ifBlank { "ASSISTANT" })
            "activeWakePhrase" -> copy(activeWakePhrase = value.ifBlank { "Okay Nabu" })
            "isMicMuted" -> copy(isMicMuted = value.toBooleanStrictOrNull() ?: isMicMuted)
            else -> copy(moduleSettings = moduleSettings + (key to value))
        }.normalized()
    }

    companion object {
        val DEFAULT_TOP_RAIL_ITEMS: Set<String> = setOf("wake", "hub", "simulate", "alerts")
        val DEFAULT_SOUND_CATEGORIES: Set<String> = OrbitSoundCategory.entries.map { it.id }.toSet()
    }
}

/**
 * Pure-Kotlin helper reading/writing string key-value configuration maps inside
 * [WidgetSlotConfig.configJson] without external serialization dependencies.
 */
class SlotConfigMap private constructor(
    private val entries: Map<String, String>
) {
    fun asMap(): Map<String, String> = entries

    fun getString(key: String, defaultValue: String = ""): String =
        entries[key] ?: defaultValue

    fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        entries[key]?.toBooleanStrictOrNull() ?: defaultValue

    fun getInt(key: String, defaultValue: Int): Int =
        entries[key]?.toIntOrNull() ?: defaultValue

    fun getStringSet(key: String, defaultValue: Set<String>): Set<String> {
        val raw = entries[key] ?: return defaultValue
        if (raw.isBlank()) return emptySet()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    fun withValue(key: String, value: String): SlotConfigMap {
        val copy = LinkedHashMap(entries)
        copy[key] = value
        return SlotConfigMap(copy)
    }

    fun withAll(values: Map<String, String>): SlotConfigMap {
        val copy = LinkedHashMap(entries)
        copy.putAll(values)
        return SlotConfigMap(copy)
    }

    fun toJson(): String = Companion.toJson(entries)

    companion object {
        fun fromJson(rawJson: String?): SlotConfigMap {
            if (rawJson.isNullOrBlank()) return SlotConfigMap(emptyMap())
            return runCatching {
                @Suppress("UNCHECKED_CAST")
                val parsed = MiniJson.parse(rawJson) as? Map<String, Any?> ?: return SlotConfigMap(emptyMap())
                val strMap = LinkedHashMap<String, String>(parsed.size)
                for ((k, v) in parsed) {
                    if (v != null) {
                        strMap[k] = v.toString()
                    }
                }
                SlotConfigMap(strMap)
            }.getOrElse { SlotConfigMap(emptyMap()) }
        }

        fun toJson(entries: Map<String, String>): String = buildString {
            append('{')
            entries.entries.forEachIndexed { idx, (k, v) ->
                if (idx > 0) append(',')
                append(MiniJson.escape(k)).append(':').append(MiniJson.escape(v))
            }
            append('}')
        }
    }
}

data class SetupReadinessFeed(
    val hasMicPermission: Boolean = true,
    val isHomeRoleHeld: Boolean = false,
    val isKioskArmed: Boolean = false,
    val isMaintenancePaused: Boolean = false,
    val isBatteryOptimizationIgnored: Boolean = false,
    val isDeviceOwner: Boolean = false
) {
    val shouldShowCard: Boolean
        get() = !hasMicPermission || !isKioskArmed || isMaintenancePaused
}

data class ApplianceHealthFeed(
    val powerSourceLabel: String = "USB",
    val isPluggedIn: Boolean = true,
    val isCharging: Boolean = true,
    val batteryPercent: Int = 80,
    val batteryTempCelsius: Float = 28.0f,
    val thermalSeverityLabel: String = "NOMINAL",
    val baseTier: PerformanceTier = PerformanceTier.TIER_1_BALANCED,
    val effectiveTier: PerformanceTier = PerformanceTier.TIER_1_BALANCED,
    val activeAlerts: List<String> = emptyList(),
    val voiceFgsStatus: String = "STOPPED",
    val linkStatus: String = "Standalone",
    val voiceRuntimeSummary: String = "",
    val gatewayLinkState: GatewayLinkState = GatewayLinkState.DISABLED_LOCAL_ONLY,
    val gatewayStatusLabel: String = "Local M3",
    val unencryptedWarning: String = ""
) {
    val isThermallyThrottled: Boolean
        get() = effectiveTier.ordinal < baseTier.ordinal

    val hasCriticalAlert: Boolean
        get() = activeAlerts.any { it.contains("CRITICAL") || it.contains("AC_POWER_LOST") } ||
            batteryTempCelsius >= 45.0f ||
            !isPluggedIn
}

data class ForecastInterval(
    val timeLabel: String,
    val tempCelsius: Int,
    val iconKind: WeatherIconKind
)

enum class WeatherIconKind {
    SUN,
    PARTLY_CLOUDY,
    CLOUDY,
    RAIN,
    NIGHT_CLEAR
}

data class WeatherFeed(
    val location: String = "Local",
    val currentTempCelsius: Int? = null,
    val conditionLabel: String = "Awaiting Gateway Feed",
    val highCelsius: Int? = null,
    val lowCelsius: Int? = null,
    val iconKind: WeatherIconKind = WeatherIconKind.PARTLY_CLOUDY,
    val isCached: Boolean = false,
    val cacheAgeMinutes: Int = 0,
    val isDemoPreview: Boolean = false,
    val forecast: List<ForecastInterval> = emptyList()
)

data class LastAnswerFeed(
    val promptText: String? = null,
    val answerText: String? = null,
    val sourceLabel: String = "Standalone",
    val timestampMs: Long = 0L
)

data class AgendaItemFeed(
    val timeLabel: String,
    val title: String,
    val relativeLabel: String
)

data class SmartHomeTileFeed(
    val entityId: String,
    val label: String,
    val stateLabel: String,
    val isOn: Boolean
)

/**
 * Pure-Kotlin JSON serializer/deserializer tailored for [AmbientPreferencesCodec]
 * so persistence round-trip tests run on the host JVM without `org.json` stubs.
 */
internal object MiniJson {
    fun escape(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    fun parse(raw: String): Any? {
        val parser = Parser(raw)
        val value = parser.readValue()
        parser.skipWhitespace()
        require(parser.isAtEnd()) { "Trailing characters in JSON." }
        return value
    }

    private class Parser(private val src: String) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= src.length

        fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        fun readValue(): Any? {
            skipWhitespace()
            if (isAtEnd()) error("Unexpected end of JSON")
            return when (src[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                else -> readNumber()
            }
        }

        private fun expect(token: String) {
            require(src.startsWith(token, pos)) { "Expected $token at $pos" }
            pos += token.length
        }

        private fun readObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = readString()
                skipWhitespace()
                require(pos < src.length && src[pos] == ':') { "Expected ':' at $pos" }
                pos++
                map[key] = readValue()
                skipWhitespace()
                require(pos < src.length) { "Unterminated object" }
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> error("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun readArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(readValue())
                skipWhitespace()
                require(pos < src.length) { "Unterminated array" }
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> error("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun readString(): String {
            require(pos < src.length && src[pos] == '"') { "Expected '\"' at $pos" }
            pos++
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(pos < src.length) { "Unterminated escape" }
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'u' -> {
                                require(pos + 4 <= src.length) { "Truncated unicode escape" }
                                val code = src.substring(pos, pos + 4).toInt(16)
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> error("Invalid escape \\$esc")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            error("Unterminated string")
        }

        private fun readNumber(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && src[pos].isDigit()) pos++
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                while (pos < src.length && src[pos].isDigit()) pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos].isDigit()) pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }
    }
}

object AmbientPreferencesCodec {
    fun encode(prefs: AmbientUiPreferences): String {
        val n = prefs.normalized()
        return buildString {
            append('{')
            append("\"prefsSchemaVersion\":2,")
            append("\"preferredTier\":").append(MiniJson.escape(n.preferredTier.name)).append(',')
            append("\"autoTierEnabled\":").append(n.autoTierEnabled).append(',')
            append("\"panelType\":").append(MiniJson.escape(n.panelType.name)).append(',')
            append("\"accentPreset\":").append(MiniJson.escape(n.accentPreset.id)).append(',')
            append("\"burnInDriftEnabled\":").append(n.burnInDriftEnabled).append(',')
            append("\"driftAmplitudeOverridePx\":").append(n.driftAmplitudeOverridePx).append(',')
            append("\"paginationStyle\":").append(MiniJson.escape(n.paginationStyle.id)).append(',')
            append("\"nightDimPolicy\":").append(MiniJson.escape(n.nightDimPolicy.id)).append(',')
            append("\"warmAmberNightNumerals\":").append(n.warmAmberNightNumerals).append(',')
            append("\"soundEffectsEnabled\":").append(n.soundEffectsEnabled).append(',')
            append("\"soundTheme\":").append(MiniJson.escape(n.soundTheme.id)).append(',')
            append("\"soundVolumePercent\":").append(n.soundVolumePercent).append(',')
            append("\"soundCategories\":[")
            n.soundCategories.forEachIndexed { idx, item ->
                if (idx > 0) append(',')
                append(MiniJson.escape(item))
            }
            append("],")
            append("\"nightSoundPolicy\":").append(MiniJson.escape(n.nightSoundPolicy.id)).append(',')
            append("\"showDemoTrigger\":").append(n.showDemoTrigger).append(',')
            append("\"visibleTopRailItems\":[")
            n.visibleTopRailItems.forEachIndexed { idx, item ->
                if (idx > 0) append(',')
                append(MiniJson.escape(item))
            }
            append("],")
            append("\"isMicMuted\":").append(n.isMicMuted).append(',')
            append("\"use24HourClock\":").append(n.use24HourClock).append(',')
            append("\"clockStyle\":").append(MiniJson.escape(n.clockStyle.id)).append(',')
            append("\"lastAnswerTtlSec\":").append(n.lastAnswerTtlSec).append(',')
            append("\"autoReturnToClock\":").append(n.autoReturnToClock).append(',')
            append("\"roomLabel\":").append(MiniJson.escape(n.roomLabel)).append(',')
            append("\"activeWakePhrase\":").append(MiniJson.escape(n.activeWakePhrase)).append(',')
            append("\"explicitDeckCustomized\":").append(n.explicitDeckCustomized).append(',')
            append("\"moduleSettings\":{")
            n.moduleSettings.entries.forEachIndexed { idx, (k, v) ->
                if (idx > 0) append(',')
                append(MiniJson.escape(k)).append(':').append(MiniJson.escape(v))
            }
            append("},")
            append("\"deck\":[")
            n.deckItems.forEachIndexed { idx, item ->
                if (idx > 0) append(',')
                val s = item.slot
                append('{')
                append("\"slotId\":").append(MiniJson.escape(s.slotId)).append(',')
                append("\"kind\":").append(MiniJson.escape(s.kind.name)).append(',')
                append("\"columnSpan\":").append(s.columnSpan).append(',')
                append("\"rowSpan\":").append(s.rowSpan).append(',')
                append("\"refreshIntervalSec\":").append(s.refreshIntervalSec).append(',')
                append("\"configJson\":").append(MiniJson.escape(s.configJson)).append(',')
                append("\"enabled\":").append(item.enabled)
                append('}')
            }
            append("]}")
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun decode(rawJson: String?): AmbientUiPreferences {
        if (rawJson.isNullOrBlank()) return AmbientUiPreferences().normalized()
        return runCatching {
            val map = MiniJson.parse(rawJson) as? Map<String, Any?> ?: return AmbientUiPreferences().normalized()
            val tierName = map["preferredTier"] as? String
            val tier = PerformanceTier.entries.firstOrNull { it.name == tierName }
                ?: PerformanceTier.TIER_1_BALANCED
            val panelName = map["panelType"] as? String
            val panel = DisplayPanelType.entries.firstOrNull { it.name == panelName }
                ?: DisplayPanelType.OLED

            val rawDeck = map["deck"] as? List<Any?>
            val deckItems = if (rawDeck != null) {
                rawDeck.mapNotNull { entry ->
                    val obj = entry as? Map<String, Any?> ?: return@mapNotNull null
                    val slotId = (obj["slotId"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val kindName = obj["kind"] as? String
                    val kind = AmbientWidgetKind.entries.firstOrNull { it.name == kindName }
                        ?: return@mapNotNull null
                    val colSpan = ((obj["columnSpan"] as? Number)?.toInt() ?: 2).coerceIn(1, 4)
                    val rowSpan = ((obj["rowSpan"] as? Number)?.toInt() ?: 1).coerceIn(1, 4)
                    val refreshSec = ((obj["refreshIntervalSec"] as? Number)?.toInt() ?: 0).coerceAtLeast(0)
                    val cfg = (obj["configJson"] as? String) ?: "{}"
                    val enabled = (obj["enabled"] as? Boolean) ?: true
                    DeckItemState(
                        slot = WidgetSlotConfig(slotId, kind, colSpan, rowSpan, refreshSec, cfg),
                        enabled = enabled
                    )
                }
            } else {
                AmbientUiDefaults.defaultDeckItems()
            }

            val showDemo = (map["showDemoTrigger"] as? Boolean) ?: true
            val rawSoundCategories = map["soundCategories"] as? List<Any?>
            val soundCats = if (rawSoundCategories != null) {
                rawSoundCategories.mapNotNull { it as? String }.toSet()
            } else {
                AmbientUiPreferences.DEFAULT_SOUND_CATEGORIES
            }
            val schemaVer = (map["prefsSchemaVersion"] as? Number)?.toInt() ?: 1
            val rawRail = map["visibleTopRailItems"] as? List<Any?>
            val railItems = if (rawRail != null) {
                rawRail.mapNotNull { it as? String }.toMutableSet().apply {
                    if (schemaVer < 2) add("hub")
                }
            } else {
                AmbientUiPreferences.DEFAULT_TOP_RAIL_ITEMS.toMutableSet().apply {
                    if (showDemo) add("simulate") else remove("simulate")
                }
            }
            val rawSoundThemeId = map["soundTheme"] as? String
            val migratedSoundTheme = if (schemaVer < 2 && (rawSoundThemeId == null || rawSoundThemeId == OrbitSoundTheme.ORBIT_GLASS.id)) {
                OrbitSoundTheme.KENNEY_INTERFACE
            } else {
                OrbitSoundTheme.fromId(rawSoundThemeId)
            }

            val rawModuleSettings = map["moduleSettings"] as? Map<String, Any?>
            val moduleSettings = if (rawModuleSettings != null) {
                rawModuleSettings.entries.mapNotNull { (k, v) -> if (v != null) k to v.toString() else null }.toMap()
            } else {
                emptyMap()
            }

            AmbientUiPreferences(
                deckItems = deckItems,
                preferredTier = tier,
                autoTierEnabled = (map["autoTierEnabled"] as? Boolean) ?: false,
                panelType = panel,
                accentPreset = AccentPreset.fromId(map["accentPreset"] as? String),
                burnInDriftEnabled = (map["burnInDriftEnabled"] as? Boolean) ?: true,
                driftAmplitudeOverridePx = (map["driftAmplitudeOverridePx"] as? Number)?.toInt() ?: 0,
                paginationStyle = PaginationMotionStyle.fromId(map["paginationStyle"] as? String),
                nightDimPolicy = NightDimPolicy.fromId(map["nightDimPolicy"] as? String),
                warmAmberNightNumerals = (map["warmAmberNightNumerals"] as? Boolean) ?: false,
                soundEffectsEnabled = (map["soundEffectsEnabled"] as? Boolean) ?: true,
                soundTheme = migratedSoundTheme,
                soundVolumePercent = (map["soundVolumePercent"] as? Number)?.toInt() ?: 60,
                soundCategories = soundCats,
                nightSoundPolicy = NightSoundPolicy.fromId(map["nightSoundPolicy"] as? String),
                showDemoTrigger = showDemo,
                visibleTopRailItems = railItems,
                isMicMuted = (map["isMicMuted"] as? Boolean) ?: false,
                use24HourClock = (map["use24HourClock"] as? Boolean) ?: true,
                clockStyle = ClockVisualStyle.fromId(map["clockStyle"] as? String),
                lastAnswerTtlSec = (map["lastAnswerTtlSec"] as? Number)?.toInt() ?: 90,
                autoReturnToClock = (map["autoReturnToClock"] as? Boolean) ?: true,
                roomLabel = ((map["roomLabel"] as? String)?.takeIf { it.isNotBlank() }) ?: "ASSISTANT",
                activeWakePhrase = ((map["activeWakePhrase"] as? String)?.takeIf { it.isNotBlank() }) ?: "Okay Nabu",
                explicitDeckCustomized = (map["explicitDeckCustomized"] as? Boolean) ?: false,
                moduleSettings = moduleSettings
            ).normalized()
        }.getOrElse {
            AmbientUiPreferences().normalized()
        }
    }
}

class AmbientPreferencesStore(context: Context) {
    private val storageContext = context.applicationContext.createDeviceProtectedStorageContext()
    private val prefs = storageContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): AmbientUiPreferences =
        AmbientPreferencesCodec.decode(prefs.getString(KEY_AMBIENT_PREFS_JSON, null))

    fun save(value: AmbientUiPreferences) {
        prefs.edit()
            .putString(KEY_AMBIENT_PREFS_JSON, AmbientPreferencesCodec.encode(value))
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "openbot_ambient_ui_prefs"
        private const val KEY_AMBIENT_PREFS_JSON = "ambient_ui_prefs_json"
    }
}
