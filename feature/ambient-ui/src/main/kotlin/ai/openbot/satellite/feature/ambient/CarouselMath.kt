package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.PerformanceTier
import kotlin.math.abs
import kotlin.math.roundToInt

data class CardTransform(
    val scale: Float,
    val translationYDp: Float,
    val alpha: Float,
    val rotationYDeg: Float,
    val focusFraction: Float
)

/**
 * Pure spatial carousel geometry, focus transforms, and fling snapping math
 * implementing UI_SPEC_M2 Section 4.1.
 */
object CarouselMath {
    const val CARD_GAP_DP: Float = 20f
    const val FLING_VELOCITY_THRESHOLD_DP_PER_SEC: Float = 650f
    const val ESCAPE_HATCH_SIZE_DP: Float = 120f

    fun computeCardWidthDp(columnSpan: Int, viewportWidthDp: Float): Float = when (columnSpan.coerceIn(1, 4)) {
        1 -> (viewportWidthDp * 0.27f).coerceIn(200f, 240f)
        2 -> (viewportWidthDp * 0.38f).coerceIn(276f, 340f)
        3 -> (viewportWidthDp * 0.48f).coerceIn(332f, 420f)
        else -> (viewportWidthDp * 0.60f).coerceIn(400f, 520f)
    }

    fun computeCardHeightDp(viewportHeightDp: Float, availableBandHeightDp: Float): Float {
        val target = (viewportHeightDp * 0.65f).coerceIn(216f, 268f)
        return target.coerceAtMost(availableBandHeightDp.coerceAtLeast(160f))
    }

    fun computeCardTransform(
        normalizedDistance: Float,
        tier: PerformanceTier,
        nightDim: Boolean
    ): CardTransform {
        val absD = abs(normalizedDistance)
        val t = absD.coerceIn(0f, 1f)
        val focusFraction = 1f - t

        val scale = if (absD <= 1f) {
            lerp(1.00f, 0.88f, t)
        } else {
            val farT = (absD - 1f).coerceIn(0f, 1f)
            lerp(0.88f, 0.84f, farT)
        }

        val translationYDp = lerp(0f, 8f, t)
        val neighborAlpha = if (nightDim) 0.28f else 0.60f
        val alpha = lerp(1.00f, neighborAlpha, t)

        val rotationYDeg = if (tier == PerformanceTier.TIER_2_HIGH_CRAFT) {
            (-normalizedDistance * 4.5f).coerceIn(-6f, 6f)
        } else {
            0f
        }

        return CardTransform(
            scale = scale,
            translationYDp = translationYDp,
            alpha = alpha,
            rotationYDeg = rotationYDeg,
            focusFraction = focusFraction
        )
    }

    fun computeNearestIndex(cardCentersPx: IntArray, scrollX: Float, viewportCenterX: Float): Int {
        if (cardCentersPx.isEmpty()) return 0
        val targetCenter = scrollX + viewportCenterX
        var bestIndex = 0
        var bestDist = Float.MAX_VALUE
        for (i in cardCentersPx.indices) {
            val dist = abs(cardCentersPx[i] - targetCenter)
            if (dist < bestDist) {
                bestDist = dist
                bestIndex = i
            }
        }
        return bestIndex
    }

    /**
     * Piecewise-linear continuous page index across [cardCentersPx] so mixed-width
     * cards (`columnSpan` 1..4) map smoothly to pagination indicator positions.
     */
    fun computeContinuousPage(cardCentersPx: IntArray, scrollX: Float, viewportCenterX: Float): Float {
        if (cardCentersPx.size <= 1) return 0f
        val targetCenter = scrollX + viewportCenterX
        val lastIdx = cardCentersPx.lastIndex
        if (targetCenter <= cardCentersPx[0]) return 0f
        if (targetCenter >= cardCentersPx[lastIdx]) return lastIdx.toFloat()

        for (i in 0 until lastIdx) {
            val left = cardCentersPx[i].toFloat()
            val right = cardCentersPx[i + 1].toFloat()
            if (targetCenter in left..right) {
                val span = (right - left).coerceAtLeast(1f)
                return i + ((targetCenter - left) / span).coerceIn(0f, 1f)
            }
        }
        return lastIdx.toFloat()
    }

    fun computeSnapTargetIndex(
        currentNearestIndex: Int,
        itemCount: Int,
        flingVelocityXPxPerSec: Float,
        density: Float
    ): Int {
        if (itemCount <= 1) return 0
        val thresholdPx = FLING_VELOCITY_THRESHOLD_DP_PER_SEC * density.coerceAtLeast(0.5f)
        val absV = abs(flingVelocityXPxPerSec)
        val delta = when {
            absV <= thresholdPx -> 0
            absV >= thresholdPx * 2.4f -> if (flingVelocityXPxPerSec < 0f) 2 else -2
            else -> if (flingVelocityXPxPerSec < 0f) 1 else -1
        }
        return (currentNearestIndex + delta).coerceIn(0, itemCount - 1)
    }

    fun computeSnapScrollX(cardCenterPx: Int, viewportWidthPx: Int): Int =
        (cardCenterPx - viewportWidthPx / 2f).roundToInt()

    fun isEscapeHatchZone(xPx: Float, yPx: Float, density: Float): Boolean {
        val edge = ESCAPE_HATCH_SIZE_DP * density.coerceAtLeast(0.5f)
        return xPx >= 0f && yPx >= 0f && xPx < edge && yPx < edge
    }

    private fun lerp(start: Float, end: Float, t: Float): Float =
        start + (end - start) * t.coerceIn(0f, 1f)
}
