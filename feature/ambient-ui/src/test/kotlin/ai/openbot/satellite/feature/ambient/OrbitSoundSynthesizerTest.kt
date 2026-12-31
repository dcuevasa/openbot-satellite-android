package ai.openbot.satellite.feature.ambient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class OrbitSoundSynthesizerTest {

    @Test
    fun wavHeaderMatchesPcm16Mono44k() {
        val wav = OrbitSoundSynthesizer.synthesizeWav(OrbitSoundTheme.ORBIT_GLASS, OrbitSoundCue.VOICE_WAKE)
        assertTrue(wav.size > 44)
        assertEquals("RIFF", wav.copyOfRange(0, 4).toString(Charsets.US_ASCII))
        assertEquals("WAVE", wav.copyOfRange(8, 12).toString(Charsets.US_ASCII))
        assertEquals("fmt ", wav.copyOfRange(12, 16).toString(Charsets.US_ASCII))
        assertEquals("data", wav.copyOfRange(36, 40).toString(Charsets.US_ASCII))

        assertEquals(36 + (wav.size - 44), readIntLE(wav, 4))
        assertEquals(16, readIntLE(wav, 16))
        assertEquals(1, readShortLE(wav, 20)) // PCM format
        assertEquals(1, readShortLE(wav, 22)) // mono
        assertEquals(OrbitSoundSynthesizer.SAMPLE_RATE_HZ, readIntLE(wav, 24))
        assertEquals(OrbitSoundSynthesizer.SAMPLE_RATE_HZ * 2, readIntLE(wav, 28))
        assertEquals(2, readShortLE(wav, 32)) // block align
        assertEquals(16, readShortLE(wav, 34)) // bits per sample
        assertEquals(wav.size - 44, readIntLE(wav, 40))
    }

    @Test
    fun allThemeAndCueClipsAreNonSilentNonClippingAndClickFree() {
        var count = 0
        for (theme in OrbitSoundTheme.entries.filter { it.source == SoundPackSource.PROCEDURAL_SYNTH }) {
            for (cue in OrbitSoundCue.entries) {
                val samples = OrbitSoundSynthesizer.synthesizePcm16(theme, cue)
                assertTrue("$theme/$cue too short: ${samples.size}", samples.size > 1_000)
                assertTrue("$theme/$cue too long: ${samples.size}", samples.size < 25_000)

                val maxAbs = samples.maxOf { abs(it.toInt()) }
                assertTrue("$theme/$cue silent/quiet: $maxAbs", maxAbs >= 2_000)
                assertTrue("$theme/$cue clipping risk: $maxAbs", maxAbs <= 28_000)

                assertEquals("$theme/$cue start click", 0.toShort(), samples.first())
                assertEquals("$theme/$cue end click", 0.toShort(), samples.last())
                count++
            }
        }
        assertEquals(39, count)
    }

    @Test
    fun distinctThemesProduceDistinctWakeEarcons() {
        val glass = OrbitSoundSynthesizer.synthesizeWav(OrbitSoundTheme.ORBIT_GLASS, OrbitSoundCue.VOICE_WAKE)
        val velvet = OrbitSoundSynthesizer.synthesizeWav(OrbitSoundTheme.VELVET_PULSE, OrbitSoundCue.VOICE_WAKE)
        val crystal = OrbitSoundSynthesizer.synthesizeWav(OrbitSoundTheme.CRYSTAL_SYNTH, OrbitSoundCue.VOICE_WAKE)

        assertFalse(glass.contentEquals(velvet))
        assertFalse(glass.contentEquals(crystal))
        assertFalse(velvet.contentEquals(crystal))
    }

    private fun readIntLE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun readShortLE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)
}
