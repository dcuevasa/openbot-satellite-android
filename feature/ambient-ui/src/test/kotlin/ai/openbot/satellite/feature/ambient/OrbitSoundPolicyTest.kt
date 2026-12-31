package ai.openbot.satellite.feature.ambient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbitSoundPolicyTest {

    @Test
    fun masterToggleMutesNormalPlaybackUnlessForcedPreview() {
        val muted = AmbientUiPreferences(soundEffectsEnabled = false, soundVolumePercent = 70)
        assertEquals(0f, OrbitSoundPolicy.computePlaybackGain(muted, OrbitSoundCue.VOICE_WAKE, isNightDimActive = false), 1e-6f)
        assertTrue(OrbitSoundPolicy.computePlaybackGain(muted, OrbitSoundCue.VOICE_WAKE, isNightDimActive = false, forceAudiblePreview = true) > 0.2f)
    }

    @Test
    fun categoryFilteringBlocksUnselectedCategories() {
        val prefs = AmbientUiPreferences(soundCategories = setOf("voice", "timers"))
        assertTrue(OrbitSoundPolicy.computePlaybackGain(prefs, OrbitSoundCue.VOICE_WAKE, isNightDimActive = false) > 0f)
        assertTrue(OrbitSoundPolicy.computePlaybackGain(prefs, OrbitSoundCue.TIMER_COMPLETE, isNightDimActive = false) > 0f)
        assertEquals(0f, OrbitSoundPolicy.computePlaybackGain(prefs, OrbitSoundCue.CAROUSEL_TICK, isNightDimActive = false), 1e-6f)
        assertEquals(0f, OrbitSoundPolicy.computePlaybackGain(prefs, OrbitSoundCue.TAP_SOFT, isNightDimActive = false), 1e-6f)
    }

    @Test
    fun nightSoundPolicyAttenuatesMutesUiAndKeepsTimerAudible() {
        val attenuate = AmbientUiPreferences(nightSoundPolicy = NightSoundPolicy.ATTENUATE, soundVolumePercent = 80)
        val dayGain = OrbitSoundPolicy.computePlaybackGain(attenuate, OrbitSoundCue.TAP_SOFT, isNightDimActive = false)
        val nightGain = OrbitSoundPolicy.computePlaybackGain(attenuate, OrbitSoundCue.TAP_SOFT, isNightDimActive = true)
        assertEquals(dayGain * 0.35f, nightGain, 1e-5f)

        val muteUi = AmbientUiPreferences(nightSoundPolicy = NightSoundPolicy.MUTE_UI, soundVolumePercent = 80)
        assertEquals(0f, OrbitSoundPolicy.computePlaybackGain(muteUi, OrbitSoundCue.TAP_SOFT, isNightDimActive = true), 1e-6f)
        assertEquals(0f, OrbitSoundPolicy.computePlaybackGain(muteUi, OrbitSoundCue.VOICE_WAKE, isNightDimActive = true), 1e-6f)
        assertTrue(OrbitSoundPolicy.computePlaybackGain(muteUi, OrbitSoundCue.TIMER_COMPLETE, isNightDimActive = true) > 0f)

        val full = AmbientUiPreferences(nightSoundPolicy = NightSoundPolicy.FULL, soundVolumePercent = 80)
        assertEquals(
            OrbitSoundPolicy.computePlaybackGain(full, OrbitSoundCue.TAP_SOFT, isNightDimActive = false),
            OrbitSoundPolicy.computePlaybackGain(full, OrbitSoundCue.TAP_SOFT, isNightDimActive = true),
            1e-6f
        )
    }

    @Test
    fun volumeScalesMonotonically() {
        val low = OrbitSoundPolicy.computePlaybackGain(AmbientUiPreferences(soundVolumePercent = 10), OrbitSoundCue.VOICE_WAKE, false)
        val mid = OrbitSoundPolicy.computePlaybackGain(AmbientUiPreferences(soundVolumePercent = 60), OrbitSoundCue.VOICE_WAKE, false)
        val high = OrbitSoundPolicy.computePlaybackGain(AmbientUiPreferences(soundVolumePercent = 100), OrbitSoundCue.VOICE_WAKE, false)
        assertTrue(low in 0.01f..mid)
        assertTrue(mid < high)
        assertTrue(high <= 1.0f)
    }

    @Test
    fun carouselPitchRateMapsAcrossRange() {
        assertEquals(1.0f, OrbitSoundPolicy.computeCarouselPitchRate(0, 1), 1e-6f)
        assertEquals(0.95f, OrbitSoundPolicy.computeCarouselPitchRate(0, 5), 1e-5f)
        assertEquals(1.01f, OrbitSoundPolicy.computeCarouselPitchRate(2, 5), 1e-5f)
        assertEquals(1.07f, OrbitSoundPolicy.computeCarouselPitchRate(4, 5), 1e-5f)
    }

    @Test
    fun tickRateLimiterEnforcesMinimumInterval() {
        assertTrue(OrbitSoundPolicy.shouldAllowTick(nowElapsedMs = 100L, lastTickElapsedMs = 0L))
        assertFalse(OrbitSoundPolicy.shouldAllowTick(nowElapsedMs = 140L, lastTickElapsedMs = 100L))
        assertTrue(OrbitSoundPolicy.shouldAllowTick(nowElapsedMs = 155L, lastTickElapsedMs = 100L))
    }
}
