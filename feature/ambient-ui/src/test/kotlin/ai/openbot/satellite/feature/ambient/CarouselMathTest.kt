package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.PerformanceTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarouselMathTest {

    @Test
    fun cardWidthsRespectSpanAndViewportClamps() {
        assertEquals(200f, CarouselMath.computeCardWidthDp(1, 640f), 0.01f)
        assertEquals(240f, CarouselMath.computeCardWidthDp(1, 1000f), 0.01f)
        assertEquals(332f, CarouselMath.computeCardWidthDp(3, 640f), 0.01f)
        assertEquals(419.04f, CarouselMath.computeCardWidthDp(3, 873f), 0.1f)
        assertEquals(420f, CarouselMath.computeCardWidthDp(3, 1200f), 0.01f)
        assertEquals(520f, CarouselMath.computeCardWidthDp(4, 1200f), 0.01f)
    }

    @Test
    fun cardHeightClampsCleanlyForLandscapeHeights() {
        assertEquals(234f, CarouselMath.computeCardHeightDp(360f, 280f), 0.01f)
        assertEquals(255.45f, CarouselMath.computeCardHeightDp(393f, 290f), 0.1f)
        assertEquals(216f, CarouselMath.computeCardHeightDp(300f, 250f), 0.01f)
        assertEquals(268f, CarouselMath.computeCardHeightDp(480f, 360f), 0.01f)
        assertEquals(210f, CarouselMath.computeCardHeightDp(420f, 210f), 0.01f)
    }

    @Test
    fun focusTransformScalesAndGatesTiltByTier() {
        val center = CarouselMath.computeCardTransform(0f, PerformanceTier.TIER_2_HIGH_CRAFT, nightDim = false)
        assertEquals(1.00f, center.scale, 0.001f)
        assertEquals(0f, center.translationYDp, 0.001f)
        assertEquals(1.00f, center.alpha, 0.001f)
        assertEquals(0f, center.rotationYDeg, 0.001f)
        assertEquals(1f, center.focusFraction, 0.001f)

        val neighborT1 = CarouselMath.computeCardTransform(1f, PerformanceTier.TIER_1_BALANCED, nightDim = false)
        assertEquals(0.88f, neighborT1.scale, 0.001f)
        assertEquals(8f, neighborT1.translationYDp, 0.001f)
        assertEquals(0.60f, neighborT1.alpha, 0.001f)
        assertEquals(0f, neighborT1.rotationYDeg, 0.001f)

        val neighborT2 = CarouselMath.computeCardTransform(1f, PerformanceTier.TIER_2_HIGH_CRAFT, nightDim = true)
        assertEquals(0.28f, neighborT2.alpha, 0.001f)
        assertEquals(-4.5f, neighborT2.rotationYDeg, 0.001f)

        val far = CarouselMath.computeCardTransform(3f, PerformanceTier.TIER_2_HIGH_CRAFT, nightDim = false)
        assertEquals(0.84f, far.scale, 0.001f)
        assertEquals(-6f, far.rotationYDeg, 0.001f)
    }

    @Test
    fun snapTargetRespectsVelocityAndBounds() {
        assertEquals(2, CarouselMath.computeSnapTargetIndex(2, 5, 100f, 2.75f))
        assertEquals(3, CarouselMath.computeSnapTargetIndex(2, 5, -2_000f, 2.75f))
        assertEquals(4, CarouselMath.computeSnapTargetIndex(2, 5, -5_000f, 2.75f))
        assertEquals(0, CarouselMath.computeSnapTargetIndex(1, 5, 5_000f, 2.75f))
        assertEquals(4, CarouselMath.computeSnapTargetIndex(4, 5, -5_000f, 2.75f))
    }

    @Test
    fun escapeHatchZoneMatches120dpTopLeftSquare() {
        assertTrue(CarouselMath.isEscapeHatchZone(0f, 0f, 2.75f))
        assertTrue(CarouselMath.isEscapeHatchZone(329f, 329f, 2.75f))
        assertFalse(CarouselMath.isEscapeHatchZone(331f, 100f, 2.75f))
        assertFalse(CarouselMath.isEscapeHatchZone(100f, 331f, 2.75f))
    }
}
