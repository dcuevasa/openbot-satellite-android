package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.DisplayPanelType
import ai.openbot.satellite.core.contracts.PerformanceTier
import ai.openbot.satellite.core.contracts.VisualTuningConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BurnInMitigationEngineTest {

    @Test
    fun lcdOrDisabledDriftReturnsZeroOffset() {
        val lcdTuning = VisualTuningConfig.forTier(PerformanceTier.TIER_2_HIGH_CRAFT, DisplayPanelType.LCD)
        val lcdOffset = BurnInMitigationEngine.computeDriftOffset(5, 2, lcdTuning, burnInDriftEnabled = true, density = 2.75f)
        assertEquals(0, lcdOffset.dx)
        assertEquals(0, lcdOffset.dy)
        assertEquals(0, lcdOffset.railInsetExtraPx)

        val oledTuning = VisualTuningConfig.forTier(PerformanceTier.TIER_1_BALANCED, DisplayPanelType.OLED)
        val disabled = BurnInMitigationEngine.computeDriftOffset(5, 2, oledTuning, burnInDriftEnabled = false, density = 2.75f)
        assertEquals(0, disabled.dx)
        assertEquals(0, disabled.dy)
    }

    @Test
    fun oledLissajousDriftUsesCoprimePeriodsAndQuadrantBias() {
        val tuning = VisualTuningConfig.forTier(PerformanceTier.TIER_1_BALANCED, DisplayPanelType.OLED)
        val phases = mutableSetOf<Pair<Int, Int>>()
        for (step in 0 until BurnInMitigationEngine.PERIOD_X * BurnInMitigationEngine.PERIOD_Y) {
            val offset = BurnInMitigationEngine.computeDriftOffset(step, quadrantStep = 0, tuning = tuning, burnInDriftEnabled = true, density = 1f)
            phases.add(offset.dx to offset.dy)
        }
        assertTrue("Expected broad Lissajous coverage, got ${phases.size}", phases.size > 40)

        val q0 = BurnInMitigationEngine.computeDriftOffset(0, 0, tuning, burnInDriftEnabled = true, density = 2f)
        val q1 = BurnInMitigationEngine.computeDriftOffset(0, 1, tuning, burnInDriftEnabled = true, density = 2f)
        assertNotEquals(q0.dx, q1.dx)
        assertEquals(0, q0.railInsetExtraPx)
        assertEquals(24, q1.railInsetExtraPx)
    }

    @Test
    fun safeInsetsReserveCutoutPlusDriftBuffer() {
        val insets = BurnInMitigationEngine.computeSafeInsets(
            cutoutLeftPx = 94,
            cutoutTopPx = 0,
            cutoutRightPx = 0,
            cutoutBottomPx = 0,
            density = 2.75f
        )
        assertTrue("Left inset must clear 94px cutout + 12dp + 8dp reserve", insets.left >= 94 + 33 + 22)
        assertTrue(insets.right >= 55 + 22)
        assertTrue(insets.top >= 33 + 22)
        assertTrue(insets.bottom >= 33 + 22)
    }

    @Test
    fun idleLoopInvariantStaysStrictlyZeroHzAtRest() {
        assertFalse(BurnInMitigationEngine.shouldRunIdleLoop(OrbitAmbientState.IDLE, isCarouselMoving = false, isDemoRunning = false))
        assertFalse(BurnInMitigationEngine.shouldRunIdleLoop(OrbitAmbientState.OFFLINE_DEGRADED, isCarouselMoving = false, isDemoRunning = false))
        assertTrue(BurnInMitigationEngine.shouldRunIdleLoop(OrbitAmbientState.LISTENING, isCarouselMoving = false, isDemoRunning = false))
        assertTrue(BurnInMitigationEngine.shouldRunIdleLoop(OrbitAmbientState.IDLE, isCarouselMoving = true, isDemoRunning = false))
        assertTrue(BurnInMitigationEngine.shouldRunIdleLoop(OrbitAmbientState.IDLE, isCarouselMoving = false, isDemoRunning = true))
    }
}
