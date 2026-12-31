package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.DisplayPanelType
import ai.openbot.satellite.core.contracts.PerformanceTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AmbientPreferencesCodecTest {

    @Test
    fun roundTripPreservesOrderTogglesAccentAndTier() {
        val original = AmbientUiPreferences(
            preferredTier = PerformanceTier.TIER_2_HIGH_CRAFT,
            panelType = DisplayPanelType.LCD,
            accentPreset = AccentPreset.AMBER_HORIZON,
            burnInDriftEnabled = false,
            nightDimPolicy = NightDimPolicy.ALWAYS_DIM,
            warmAmberNightNumerals = true,
            soundEffectsEnabled = false,
            soundTheme = OrbitSoundTheme.VELVET_PULSE,
            soundVolumePercent = 40,
            soundCategories = setOf("voice", "timers"),
            nightSoundPolicy = NightSoundPolicy.MUTE_UI,
            showDemoTrigger = false,
            isMicMuted = true,
            use24HourClock = false,
            clockStyle = ClockVisualStyle.SPLIT_MINIMAL,
            lastAnswerTtlSec = 300,
            roomLabel = "LIVING \"HUB\"",
            activeWakePhrase = "Hey Jarvis"
        )
            .moveSlot(AmbientUiDefaults.SLOT_WEATHER, -1)
            .setSlotEnabled(AmbientUiDefaults.SLOT_SMART_HOME, true)

        val encoded = AmbientPreferencesCodec.encode(original)
        val decoded = AmbientPreferencesCodec.decode(encoded)

        assertEquals(PerformanceTier.TIER_2_HIGH_CRAFT, decoded.preferredTier)
        assertEquals(DisplayPanelType.LCD, decoded.panelType)
        assertEquals(AccentPreset.AMBER_HORIZON, decoded.accentPreset)
        assertFalse(decoded.burnInDriftEnabled)
        assertEquals(NightDimPolicy.ALWAYS_DIM, decoded.nightDimPolicy)
        assertTrue(decoded.warmAmberNightNumerals)
        assertFalse(decoded.soundEffectsEnabled)
        assertEquals(OrbitSoundTheme.VELVET_PULSE, decoded.soundTheme)
        assertEquals(40, decoded.soundVolumePercent)
        assertEquals(setOf("voice", "timers"), decoded.soundCategories)
        assertEquals(NightSoundPolicy.MUTE_UI, decoded.nightSoundPolicy)
        assertFalse(decoded.showDemoTrigger)
        assertTrue(decoded.isMicMuted)
        assertFalse(decoded.use24HourClock)
        assertEquals(ClockVisualStyle.SPLIT_MINIMAL, decoded.clockStyle)
        assertEquals(300, decoded.lastAnswerTtlSec)
        assertEquals("LIVING \"HUB\"", decoded.roomLabel)
        assertEquals("Hey Jarvis", decoded.activeWakePhrase)
        assertEquals(AmbientUiDefaults.SLOT_WEATHER, decoded.deckItems.first().slot.slotId)
        assertTrue(decoded.deckItems.first { it.slot.slotId == AmbientUiDefaults.SLOT_SMART_HOME }.enabled)
    }

    @Test
    fun micMuteRoundTripsViaModularControlValueMap() {
        val base = AmbientUiPreferences(isMicMuted = false)
        assertEquals("false", base.toControlValueMap()["isMicMuted"])
        val muted = base.withControlValue("isMicMuted", "true")
        assertTrue(muted.isMicMuted)
        assertEquals("true", muted.toControlValueMap()["isMicMuted"])
        val unmuted = muted.withControlValue("isMicMuted", "false")
        assertFalse(unmuted.isMicMuted)
    }

    @Test
    fun cannotDisableLastRemainingCard() {
        var prefs = AmbientUiPreferences()
        val ids = prefs.deckItems.map { it.slot.slotId }
        for (id in ids) {
            prefs = prefs.setSlotEnabled(id, false)
        }
        assertEquals(1, prefs.enabledSlots().size)
    }

    @Test
    fun schemaV1PreferencesMigrateDefaultSoundPackAndAddHubRailItem() {
        val v1DefaultJson = """{"preferredTier":"TIER_2_HIGH_CRAFT","soundTheme":"orbit_glass","visibleTopRailItems":["wake","simulate","alerts"]}"""
        val migrated = AmbientPreferencesCodec.decode(v1DefaultJson)
        assertEquals(OrbitSoundTheme.KENNEY_INTERFACE, migrated.soundTheme)
        assertTrue("hub" in migrated.visibleTopRailItems)

        val v1ExplicitSynthJson = """{"soundTheme":"velvet_pulse","visibleTopRailItems":["wake"]}"""
        val preserved = AmbientPreferencesCodec.decode(v1ExplicitSynthJson)
        assertEquals(OrbitSoundTheme.VELVET_PULSE, preserved.soundTheme)
        assertTrue("hub" in preserved.visibleTopRailItems)
    }

    @Test
    fun malformedJsonFallsBackCleanlyToDefaults() {
        val decoded = AmbientPreferencesCodec.decode("{not-valid-json")
        assertEquals(PerformanceTier.TIER_1_BALANCED, decoded.preferredTier)
        assertEquals(DisplayPanelType.OLED, decoded.panelType)
        assertEquals(AccentPreset.ORBIT_CYAN, decoded.accentPreset)
        assertTrue(decoded.enabledSlots().isNotEmpty())
        assertFalse(decoded.deckItems.first { it.slot.slotId == AmbientUiDefaults.SLOT_SMART_HOME }.enabled)
    }
}
