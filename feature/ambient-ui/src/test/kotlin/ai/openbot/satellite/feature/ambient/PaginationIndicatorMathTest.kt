package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.PerformanceTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaginationIndicatorMathTest {

    @Test
    fun continuousPageInterpolatesAcrossMixedWidthCards() {
        // Card centers with asymmetric spacing (e.g. wide 3c clock next to 2c weather next to 1c note).
        val centers = intArrayOf(0, 400, 650, 900)
        assertEquals(0f, CarouselMath.computeContinuousPage(centers, -100f, 0f), 0.001f)
        assertEquals(0f, CarouselMath.computeContinuousPage(centers, 0f, 0f), 0.001f)
        assertEquals(0.5f, CarouselMath.computeContinuousPage(centers, 200f, 0f), 0.001f)
        assertEquals(1.0f, CarouselMath.computeContinuousPage(centers, 400f, 0f), 0.001f)
        assertEquals(1.4f, CarouselMath.computeContinuousPage(centers, 500f, 0f), 0.001f)
        assertEquals(3.0f, CarouselMath.computeContinuousPage(centers, 1200f, 0f), 0.001f)
    }

    @Test
    fun totalTrackWidthIsInvariantAcrossFractionalScrollPositions() {
        val density = 2.75f
        val count = 6
        val expectedWidth = PaginationIndicatorMath.computeTotalTrackWidthPx(count, density)

        val positions = floatArrayOf(0f, 0.15f, 0.5f, 0.85f, 1.0f, 2.33f, 4.99f, 5.0f)
        for (p in positions) {
            val frame = PaginationIndicatorMath.computeFrame(
                continuousPage = p,
                count = count,
                viewWidth = 2400f,
                density = density,
                style = PaginationMotionStyle.PLASMA_FLARE,
                tier = PerformanceTier.TIER_2_HIGH_CRAFT,
                velocityPagesPerSec = 2.0f,
                isMoving = true
            )
            assertEquals("Track width shifted at page=$p", expectedWidth, frame.totalTrackWidth, 0.01f)
        }
    }

    @Test
    fun autoStyleResolvesPerPerformanceTier() {
        assertEquals(
            PaginationMotionStyle.MINIMAL_SNAP,
            PaginationMotionStyle.AUTO_BY_TIER.resolveForTier(PerformanceTier.TIER_0_ULTRA_LIGHT)
        )
        assertEquals(
            PaginationMotionStyle.LIQUID_WORM,
            PaginationMotionStyle.AUTO_BY_TIER.resolveForTier(PerformanceTier.TIER_1_BALANCED)
        )
        assertEquals(
            PaginationMotionStyle.PLASMA_FLARE,
            PaginationMotionStyle.AUTO_BY_TIER.resolveForTier(PerformanceTier.TIER_2_HIGH_CRAFT)
        )
        assertEquals(
            PaginationMotionStyle.PLASMA_FLARE,
            PaginationMotionStyle.PLASMA_FLARE.resolveForTier(PerformanceTier.TIER_0_ULTRA_LIGHT)
        )
    }

    @Test
    fun liquidWormAndPlasmaFlareStretchMidScrollAndSettleToRest() {
        val density = 2.0f
        val rest = PaginationIndicatorMath.computeFrame(
            continuousPage = 1.0f,
            count = 5,
            viewWidth = 1000f,
            density = density,
            style = PaginationMotionStyle.PLASMA_FLARE,
            tier = PerformanceTier.TIER_2_HIGH_CRAFT,
            velocityPagesPerSec = 0f,
            isMoving = false
        )
        val restWidth = rest.capsuleRight - rest.capsuleLeft
        assertEquals(PaginationIndicatorMath.ACTIVE_CAPSULE_REST_DP * density, restWidth, 0.1f)
        assertEquals(0f, rest.motionEnergy, 0.001f)
        assertTrue(rest.droplets.isEmpty())
        assertTrue(rest.dots.all { it.centerYOffset == 0f })

        val wormMid = PaginationIndicatorMath.computeFrame(
            continuousPage = 1.5f,
            count = 5,
            viewWidth = 1000f,
            density = density,
            style = PaginationMotionStyle.LIQUID_WORM,
            tier = PerformanceTier.TIER_1_BALANCED,
            velocityPagesPerSec = 1.5f,
            isMoving = true
        )
        val wormWidth = wormMid.capsuleRight - wormMid.capsuleLeft
        assertTrue("Expected liquid worm mid-scroll stretch > 1.5x rest width", wormWidth > restWidth * 1.5f)
        assertTrue(wormMid.droplets.isEmpty())

        val plasmaMid = PaginationIndicatorMath.computeFrame(
            continuousPage = 1.5f,
            count = 5,
            viewWidth = 1000f,
            density = density,
            style = PaginationMotionStyle.PLASMA_FLARE,
            tier = PerformanceTier.TIER_2_HIGH_CRAFT,
            velocityPagesPerSec = 3.5f,
            isMoving = true
        )
        val plasmaWidth = plasmaMid.capsuleRight - plasmaMid.capsuleLeft
        assertTrue("Expected plasma flare width >= liquid worm width", plasmaWidth >= wormWidth)
        assertTrue("Expected plasma wake droplets mid-scroll", plasmaMid.droplets.size == 4)
        assertTrue("Expected magnetic vertical lift on nearby dots", plasmaMid.dots.any { it.centerYOffset < -0.5f })
        assertTrue("Expected directional specular bias", plasmaMid.specularCoreBias > 0.1f)
    }

    @Test
    fun arrivalFlareTerminatesCleanlyAt220MsForZeroHzIdle() {
        val start = PaginationIndicatorMath.computeFlareState(0L)
        assertTrue(start.active)
        assertTrue(start.alpha > 0.5f)

        val mid = PaginationIndicatorMath.computeFlareState(110L)
        assertTrue(mid.active)
        assertTrue(mid.extraRadiusDp > start.extraRadiusDp)
        assertTrue(mid.alpha < start.alpha)

        val done = PaginationIndicatorMath.computeFlareState(220L)
        assertFalse(done.active)
        assertEquals(0f, done.alpha, 0.001f)
        assertEquals(0f, done.extraRadiusDp, 0.001f)
    }

    @Test
    fun touchMappingSelectsExpectedCardIndices() {
        val density = 2.0f
        val viewW = 1000f
        val count = 5
        val trackW = PaginationIndicatorMath.computeTotalTrackWidthPx(count, density)
        val left = (viewW - trackW) * 0.5f

        assertEquals(0, PaginationIndicatorMath.mapTouchXToPageIndex(left - 20f, viewW, count, density))
        assertEquals(2, PaginationIndicatorMath.mapTouchXToPageIndex(viewW * 0.5f, viewW, count, density))
        assertEquals(4, PaginationIndicatorMath.mapTouchXToPageIndex(left + trackW + 20f, viewW, count, density))
    }
}
