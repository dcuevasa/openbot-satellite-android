package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.DisplayPanelType
import ai.openbot.satellite.core.contracts.VisualTuningConfig
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

data class SafeInsetsPx(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

data class BurnInOffsetPx(
    val dx: Int,
    val dy: Int,
    val quadrantIndex: Int,
    val railInsetExtraPx: Int
)

/**
 * Discrete coprime Lissajous pixel-drift, macro quadrant shifting, cutout-safe margin
 * calculation, and strict `0 Hz` idle quiescence check (UI_SPEC_M2 Section 6).
 */
object BurnInMitigationEngine {
    const val PERIOD_X: Int = 13
    const val PERIOD_Y: Int = 17
    const val DRIFT_RESERVE_DP: Float = 8f

    fun computeSafeInsets(
        cutoutLeftPx: Int,
        cutoutTopPx: Int,
        cutoutRightPx: Int,
        cutoutBottomPx: Int,
        density: Float
    ): SafeInsetsPx {
        val d = density.coerceAtLeast(0.5f)
        val driftReserve = (DRIFT_RESERVE_DP * d).roundToInt()
        val left = max((20f * d).roundToInt(), cutoutLeftPx + (12f * d).roundToInt()) + driftReserve
        val right = max((20f * d).roundToInt(), cutoutRightPx + (12f * d).roundToInt()) + driftReserve
        val top = max((12f * d).roundToInt(), cutoutTopPx + (6f * d).roundToInt()) + driftReserve
        val bottom = max((12f * d).roundToInt(), cutoutBottomPx + (6f * d).roundToInt()) + driftReserve
        return SafeInsetsPx(left = left, top = top, right = right, bottom = bottom)
    }

    fun computeDriftOffset(
        step: Int,
        quadrantStep: Int,
        tuning: VisualTuningConfig,
        burnInDriftEnabled: Boolean,
        density: Float
    ): BurnInOffsetPx {
        if (tuning.panelType == DisplayPanelType.LCD || !burnInDriftEnabled || tuning.pixelShiftAmplitudePx == 0) {
            return BurnInOffsetPx(dx = 0, dy = 0, quadrantIndex = 0, railInsetExtraPx = 0)
        }

        val normalizedStep = if (step >= 0) step else 0
        val amp = tuning.pixelShiftAmplitudePx.toDouble()
        val lissajousX = (amp * sin(2.0 * PI * (normalizedStep % PERIOD_X) / PERIOD_X.toDouble())).roundToInt()
        val lissajousY = (amp * cos(2.0 * PI * (normalizedStep % PERIOD_Y) / PERIOD_Y.toDouble())).roundToInt()

        val d = density.coerceAtLeast(0.5f)
        val qIdx = (if (quadrantStep >= 0) quadrantStep else 0) % 4
        val qxBase = (6f * d).roundToInt()
        val qyBase = (4f * d).roundToInt()
        val (qx, qy) = when (qIdx) {
            0 -> -qxBase to -qyBase
            1 -> qxBase to -qyBase
            2 -> qxBase to qyBase
            else -> -qxBase to qyBase
        }

        val railExtra = if (qIdx % 2 == 0) 0 else (12f * d).roundToInt()
        return BurnInOffsetPx(
            dx = lissajousX + qx,
            dy = lissajousY + qy,
            quadrantIndex = qIdx,
            railInsetExtraPx = railExtra
        )
    }

    /**
     * Strict 0 Hz invariant: returns true ONLY when active motion or visible
     * voice states genuinely require frame callbacks.
     */
    fun shouldRunIdleLoop(
        state: OrbitAmbientState,
        isCarouselMoving: Boolean,
        isDemoRunning: Boolean
    ): Boolean {
        val isActiveState = state != OrbitAmbientState.IDLE && state != OrbitAmbientState.OFFLINE_DEGRADED
        return isActiveState || isCarouselMoving || isDemoRunning
    }
}
