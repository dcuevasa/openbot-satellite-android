package ai.openbot.satellite.feature.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class PcmPreRollRingBufferTest {

    @Test
    fun `writes and copies chronologically across wrap seam`() {
        val ring = PcmPreRollRingBuffer(capacitySamples = 8)
        val first = shortArrayOf(1, 2, 3, 4, 5)
        ring.write(first)
        assertEquals(5, ring.availableSamples)

        val second = shortArrayOf(6, 7, 8, 9, 10)
        ring.write(second)
        assertEquals(8, ring.availableSamples)
        assertEquals(10L, ring.totalSamplesWritten)

        val out = ShortArray(8)
        val copied = ring.copyLatestInto(out)
        assertEquals(8, copied)
        assertArrayEquals(shortArrayOf(3, 4, 5, 6, 7, 8, 9, 10), out)

        val latest3 = ShortArray(3)
        assertEquals(3, ring.copyLatestInto(latest3))
        assertArrayEquals(shortArrayOf(8, 9, 10), latest3)
    }

    @Test
    fun `oversized write retains exact tail without overflow`() {
        val ring = PcmPreRollRingBuffer(capacitySamples = 4)
        val big = shortArrayOf(10, 20, 30, 40, 50, 60, 70)
        ring.write(big)

        assertEquals(4, ring.availableSamples)
        assertEquals(7L, ring.totalSamplesWritten)

        val out = ShortArray(4)
        assertEquals(4, ring.copyLatestInto(out))
        assertArrayEquals(shortArrayOf(40, 50, 60, 70), out)
    }

    @Test
    fun `clear wipes available samples and counters`() {
        val ring = PcmPreRollRingBuffer(capacitySamples = 4)
        ring.write(shortArrayOf(1, 2, 3))
        ring.clear()

        assertEquals(0, ring.availableSamples)
        assertEquals(0L, ring.totalSamplesWritten)
        val out = ShortArray(4) { 99 }
        assertEquals(0, ring.copyLatestInto(out))
    }

    @Test
    fun `audio level math distinguishes silence from speech and clamps clipping`() {
        val silence = ShortArray(320)
        assertEquals(0f, AudioLevelMath.computeNormalizedRms(silence), 0.0001f)

        val speech = ShortArray(320) { i ->
            (sin(2.0 * PI * 440.0 * i / 16000.0) * 4000.0).toInt().toShort()
        }
        val speechRms = AudioLevelMath.computeNormalizedRms(speech)
        assertTrue("Expected speech RMS in (0.4, 1.0), got $speechRms", speechRms in 0.4f..1.0f)

        val fullScale = ShortArray(320) { Short.MAX_VALUE }
        assertEquals(1f, AudioLevelMath.computeNormalizedRms(fullScale), 0.0001f)
    }
}
