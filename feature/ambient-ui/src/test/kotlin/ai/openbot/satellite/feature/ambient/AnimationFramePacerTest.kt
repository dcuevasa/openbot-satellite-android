package ai.openbot.satellite.feature.ambient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimationFramePacerTest {

    @Test
    fun enforcesTierFrameBudgets() {
        val t0 = AnimationFramePacer.frameIntervalNs(15)
        val t1 = AnimationFramePacer.frameIntervalNs(30)
        val t2 = AnimationFramePacer.frameIntervalNs(60)
        assertEquals(66_666_666L, t0)
        assertEquals(33_333_333L, t1)
        assertEquals(16_666_666L, t2)

        assertTrue(AnimationFramePacer.shouldRenderFrame(1_000L, 0L, 15))
        assertFalse(AnimationFramePacer.shouldRenderFrame(33_000_000L, 1_000L, 15))
        assertTrue(AnimationFramePacer.shouldRenderFrame(66_000_000L, 1_000L, 15))

        assertFalse(AnimationFramePacer.shouldRenderFrame(16_666_667L, 0L + 1L, 30))
        assertTrue(AnimationFramePacer.shouldRenderFrame(33_333_334L, 1L, 30))

        // Allows slight vsync jitter on 60 Hz panels.
        assertTrue(AnimationFramePacer.shouldRenderFrame(16_000_000L, 1L, 60))
    }

    @Test
    fun computesMeasuredFpsFromTimestampWindow() {
        val samples = longArrayOf(0L, 33_333_333L, 66_666_666L, 100_000_000L)
        assertEquals(30.0f, AnimationFramePacer.computeMeasuredFps(samples, 4), 0.2f)
        assertEquals(0f, AnimationFramePacer.computeMeasuredFps(samples, 1), 0.001f)
    }
}
