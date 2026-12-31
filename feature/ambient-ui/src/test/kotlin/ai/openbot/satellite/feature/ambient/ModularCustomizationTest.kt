package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.AmbientWidgetKind
import ai.openbot.satellite.core.contracts.CustomizationSectionDescriptor
import ai.openbot.satellite.core.contracts.CustomizationSectionProvider
import ai.openbot.satellite.core.contracts.MultiSelectControl
import ai.openbot.satellite.core.contracts.ToggleControl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModularCustomizationTest {

    @After
    fun tearDown() {
        AmbientWidgetRegistry.resetToBuiltIns()
    }

    @Test
    fun slotConfigMapRoundTripsEscapedStringsAndSets() {
        val cfg = SlotConfigMap.fromJson("{}")
            .withValue("title", "GUEST \"WIFI\"")
            .withValue("accentBorder", "true")
            .withValue("ttlSec", "120")
            .withValue("metrics", "power,temp,tier")

        val decoded = SlotConfigMap.fromJson(cfg.toJson())
        assertEquals("GUEST \"WIFI\"", decoded.getString("title"))
        assertTrue(decoded.getBoolean("accentBorder", false))
        assertEquals(120, decoded.getInt("ttlSec", 90))
        assertEquals(setOf("power", "temp", "tier"), decoded.getStringSet("metrics", emptySet()))
    }

    @Test
    fun multiInstanceBlueprintsAddDuplicateResizeAndRemoveCleanly() {
        val clockBp = AmbientWidgetRegistry.getBlueprint(AmbientWidgetBlueprint.BLUEPRINT_CLOCK)!!
        val pinboardBp = AmbientWidgetRegistry.getBlueprint(AmbientWidgetBlueprint.BLUEPRINT_PINBOARD)!!

        val (withSecondClock, clock2Id) = AmbientUiPreferences().addSlotInstance(
            clockBp,
            overrides = mapOf("label" to "TOKYO", "timezone" to "Asia/Tokyo")
        )
        assertNotEquals(AmbientUiDefaults.SLOT_CLOCK, clock2Id)
        assertTrue(withSecondClock.explicitDeckCustomized)

        val resized = withSecondClock
            .updateSlotColumnSpan(clock2Id, 2)
            .updateSlotConfig(clock2Id, "use24h", "false")
        val clock2Slot = resized.deckItems.first { it.slot.slotId == clock2Id }.slot
        assertEquals(2, clock2Slot.columnSpan)
        assertFalse(SlotConfigMap.fromJson(clock2Slot.configJson).getBoolean("use24h", true))
        assertEquals("Clock • TOKYO", AmbientWidgetRegistry.displayTitle(clock2Slot))

        val (withPinboard, pinId) = resized.addSlotInstance(pinboardBp, overrides = mapOf("title" to "FOCUS"))
        val (withDupPin, pinDupId) = withPinboard.duplicateSlotInstance(pinId)
        assertTrue(pinDupId != null && pinDupId != pinId)

        val removed = withDupPin.removeSlotInstance(pinId)
        assertFalse(removed.deckItems.any { it.slot.slotId == pinId })
        assertTrue(removed.deckItems.any { it.slot.slotId == pinDupId })

        val encoded = AmbientPreferencesCodec.encode(removed)
        val decoded = AmbientPreferencesCodec.decode(encoded)
        assertTrue(decoded.explicitDeckCustomized)
        assertTrue(decoded.deckItems.any { it.slot.slotId == clock2Id })
        assertTrue(decoded.deckItems.any { it.slot.slotId == pinDupId })
        assertFalse(decoded.deckItems.any { it.slot.slotId == pinId })
    }

    @Test
    fun removedStarterCardStaysRemovedAfterCodecRoundTrip() {
        val afterRemove = AmbientUiPreferences().removeSlotInstance(AmbientUiDefaults.SLOT_WEATHER)
        val decoded = AmbientPreferencesCodec.decode(AmbientPreferencesCodec.encode(afterRemove))
        assertTrue(decoded.explicitDeckCustomized)
        assertFalse(decoded.deckItems.any { it.slot.slotId == AmbientUiDefaults.SLOT_WEATHER })
    }

    @Test
    fun registryAcceptsCustomExternalBlueprint() {
        val customBp = AmbientWidgetBlueprint(
            blueprintId = "custom_sensor_card",
            displayName = "Air Quality",
            description = "External module blueprint",
            kind = AmbientWidgetKind.DEVICE_HEALTH,
            defaultColumnSpan = 2,
            allowMultipleInstances = true,
            defaultConfig = mapOf("room" to "Office")
        )
        AmbientWidgetRegistry.registerBlueprint(customBp)
        val retrieved = AmbientWidgetRegistry.getBlueprint("custom_sensor_card")
        assertEquals("Air Quality", retrieved?.displayName)

        val (prefs, newId) = AmbientUiPreferences().addSlotInstance(customBp)
        val slot = prefs.deckItems.first { it.slot.slotId == newId }.slot
        assertEquals("custom_sensor_card", AmbientWidgetRegistry.resolveBlueprintId(slot))
    }

    @Test
    fun preferencesPersistPaginationStyleDriftOverrideRailAndModuleSettings() {
        val prefs = AmbientUiPreferences()
            .withControlValue("paginationStyle", PaginationMotionStyle.PLASMA_FLARE.id)
            .withControlValue("driftAmplitudeOverridePx", "10")
            .withControlValue("visibleTopRailItems", "wake,alerts")
            .withControlValue("future.voice.sensitivity", "0.72")

        val decoded = AmbientPreferencesCodec.decode(AmbientPreferencesCodec.encode(prefs))
        assertEquals(PaginationMotionStyle.PLASMA_FLARE, decoded.paginationStyle)
        assertEquals(10, decoded.driftAmplitudeOverridePx)
        assertEquals(setOf("wake", "alerts"), decoded.visibleTopRailItems)
        assertFalse(decoded.showDemoTrigger)
        assertEquals("0.72", decoded.moduleSettings["future.voice.sensitivity"])
    }

    @Test
    fun externalCustomizationSectionProviderContractWorksPurely() {
        val provider = object : CustomizationSectionProvider {
            override val sectionId = "m3_voice_preview"
            override fun buildSection(currentValues: Map<String, String>) = CustomizationSectionDescriptor(
                sectionId = sectionId,
                tabLabel = "Voice",
                headerTitle = "Local Voice Engine",
                order = 50,
                controls = listOf(ToggleControl(key = "vadGate", title = "Enable VAD Gate", defaultValue = true))
            )
        }
        val desc = provider.buildSection(emptyMap())
        assertEquals("m3_voice_preview", desc.sectionId)
        assertEquals(1, desc.controls.size)
    }

    @Test
    fun quickControlsBlueprintIncludesSoundFxTile() {
        val quickBp = AmbientWidgetRegistry.getBlueprint(AmbientWidgetBlueprint.BLUEPRINT_QUICK_CONTROLS)!!
        val tilesControl = quickBp.settingsSchema.filterIsInstance<MultiSelectControl>().first { it.key == "tiles" }
        assertTrue(tilesControl.options.any { it.id == "sound_fx" })
    }
}
