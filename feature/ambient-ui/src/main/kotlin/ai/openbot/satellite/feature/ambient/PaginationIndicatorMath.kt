package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.PerformanceTier
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class PaginationMotionStyle(val id: String, val label: String) {
    AUTO_BY_TIER("auto", "Auto (By Tier)"),
    PLASMA_FLARE("plasma_flare", "Plasma Flare"),
    LIQUID_WORM("liquid_worm", "Liquid Worm"),
    MINIMAL_SNAP("minimal", "Minimal Snap");

    fun resolveForTier(tier: PerformanceTier): PaginationMotionStyle = when (this) {
        AUTO_BY_TIER -> when (tier) {
            PerformanceTier.TIER_0_ULTRA_LIGHT -> MINIMAL_SNAP
            PerformanceTier.TIER_1_BALANCED -> LIQUID_WORM
            PerformanceTier.TIER_2_HIGH_CRAFT -> PLASMA_FLARE
        }
        else -> this
    }

    companion object {
        fun fromId(id: String?): PaginationMotionStyle =
            entries.firstOrNull { it.id == id } ?: AUTO_BY_TIER
    }
}

data class PaginationDotFrame(
    val centerX: Float,
    val centerYOffset: Float,
    val radius: Float,
    val accentMix: Float,
    val alpha: Float
)

data class PaginationWakeDroplet(
    val centerX: Float,
    val centerYOffset: Float,
    val radius: Float,
    val alpha: Float
)

data class PaginationRenderFrame(
    val totalTrackWidth: Float,
    val capsuleLeft: Float,
    val capsuleRight: Float,
    val capsuleThickness: Float,
    val glowAlpha: Float,
    val specularCoreBias: Float,
    val motionEnergy: Float,
    val resolvedStyle: PaginationMotionStyle,
    val dots: List<PaginationDotFrame>,
    val droplets: List<PaginationWakeDroplet>
)

data class PaginationFlareState(
    val active: Boolean,
    val progress: Float,
    val extraRadiusDp: Float,
    val alpha: Float
)

/**
 * Reusable pre-allocated buffer for zero-GC `onDraw()` pagination rendering.
 */
class PaginationRenderBuffer(initialCapacity: Int = 16) {
    var totalTrackWidth: Float = 0f
    var capsuleLeft: Float = 0f
    var capsuleRight: Float = 0f
    var capsuleThickness: Float = 0f
    var glowAlpha: Float = 0f
    var specularCoreBias: Float = 0f
    var motionEnergy: Float = 0f
    var resolvedStyle: PaginationMotionStyle = PaginationMotionStyle.LIQUID_WORM

    var dotCount: Int = 0
    var dotX: FloatArray = FloatArray(initialCapacity.coerceAtLeast(1))
    var dotYOffset: FloatArray = FloatArray(initialCapacity.coerceAtLeast(1))
    var dotRadius: FloatArray = FloatArray(initialCapacity.coerceAtLeast(1))
    var dotAccentMix: FloatArray = FloatArray(initialCapacity.coerceAtLeast(1))
    var dotAlpha: FloatArray = FloatArray(initialCapacity.coerceAtLeast(1))

    var slotLeft: FloatArray = FloatArray(initialCapacity.coerceAtLeast(1))
    var slotRight: FloatArray = FloatArray(initialCapacity.coerceAtLeast(1))
    var slotCenter: FloatArray = FloatArray(initialCapacity.coerceAtLeast(1))

    var dropletCount: Int = 0
    val dropletX: FloatArray = FloatArray(4)
    val dropletYOffset: FloatArray = FloatArray(4)
    val dropletRadius: FloatArray = FloatArray(4)
    val dropletAlpha: FloatArray = FloatArray(4)

    fun ensureCapacity(count: Int) {
        if (dotX.size >= count) return
        val newCap = max(count, dotX.size * 2)
        dotX = FloatArray(newCap)
        dotYOffset = FloatArray(newCap)
        dotRadius = FloatArray(newCap)
        dotAccentMix = FloatArray(newCap)
        dotAlpha = FloatArray(newCap)
        slotLeft = FloatArray(newCap)
        slotRight = FloatArray(newCap)
        slotCenter = FloatArray(newCap)
    }
}

/**
 * Pure JVM-testable geometry and motion math for the bottom carousel pagination
 * indicator.
 *
 * Guarantees constant total track width across all fractional scroll values so
 * the indicator bar never jitters horizontally while animating.
 */
object PaginationIndicatorMath {
    const val DOT_SIZE_DP: Float = 4f
    const val ACTIVE_CAPSULE_REST_DP: Float = 22f
    const val GAP_DP: Float = 8f
    const val ARRIVAL_FLARE_DURATION_MS: Long = 220L

    fun computeTotalTrackWidthPx(count: Int, density: Float): Float {
        if (count <= 0) return 0f
        val d = density.coerceAtLeast(0.5f)
        if (count == 1) return ACTIVE_CAPSULE_REST_DP * d
        val widthDp = count * DOT_SIZE_DP + (ACTIVE_CAPSULE_REST_DP - DOT_SIZE_DP) + (count - 1) * GAP_DP
        return widthDp * d
    }

    fun computeFlareState(elapsedMs: Long, durationMs: Long = ARRIVAL_FLARE_DURATION_MS): PaginationFlareState {
        if (elapsedMs < 0L || elapsedMs >= durationMs || durationMs <= 0L) {
            return PaginationFlareState(active = false, progress = 1f, extraRadiusDp = 0f, alpha = 0f)
        }
        val t = (elapsedMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        val eased = 1f - (1f - t) * (1f - t)
        return PaginationFlareState(
            active = true,
            progress = t,
            extraRadiusDp = 11f * eased,
            alpha = 0.70f * (1f - t) * (1f - 0.35f * t)
        )
    }

    fun mapTouchXToPageIndex(touchX: Float, viewWidth: Float, count: Int, density: Float): Int {
        if (count <= 1) return 0
        val trackW = computeTotalTrackWidthPx(count, density)
        val left = (viewWidth - trackW) * 0.5f
        val rel = ((touchX - left) / max(1f, trackW)).coerceIn(0f, 1f)
        return (rel * (count - 1) + 0.5f).toInt().coerceIn(0, count - 1)
    }

    fun computeFrameInto(
        out: PaginationRenderBuffer,
        continuousPage: Float,
        count: Int,
        viewWidth: Float,
        density: Float,
        style: PaginationMotionStyle,
        tier: PerformanceTier,
        velocityPagesPerSec: Float,
        isMoving: Boolean
    ) {
        val resolved = style.resolveForTier(tier)
        out.resolvedStyle = resolved
        if (count <= 0) {
            out.totalTrackWidth = 0f
            out.capsuleLeft = 0f
            out.capsuleRight = 0f
            out.capsuleThickness = DOT_SIZE_DP * density
            out.glowAlpha = 0f
            out.specularCoreBias = 0f
            out.motionEnergy = 0f
            out.dotCount = 0
            out.dropletCount = 0
            return
        }

        out.ensureCapacity(count)
        val d = density.coerceAtLeast(0.5f)
        val clampedPage = continuousPage.coerceIn(0f, (count - 1).coerceAtLeast(0).toFloat())
        val baseDotPx = DOT_SIZE_DP * d
        val activeExtraPx = (ACTIVE_CAPSULE_REST_DP - DOT_SIZE_DP) * d
        val gapPx = GAP_DP * d
        val totalTrackW = computeTotalTrackWidthPx(count, d)
        val trackStartX = (viewWidth - totalTrackW) * 0.5f

        var cursorX = trackStartX
        for (i in 0 until count) {
            val weight = (1f - abs(i - clampedPage)).coerceIn(0f, 1f)
            val w = baseDotPx + activeExtraPx * weight
            out.slotLeft[i] = cursorX
            out.slotRight[i] = cursorX + w
            out.slotCenter[i] = cursorX + w * 0.5f
            cursorX += w + gapPx
        }

        val k = floor(clampedPage).toInt().coerceIn(0, count - 1)
        val next = min(count - 1, k + 1)
        val f = (clampedPage - k).coerceIn(0f, 1f)
        val velEnergy = (abs(velocityPagesPerSec) / 5f).coerceIn(0f, 1f)
        val rawPhaseEnergy = sin(PI * f).toFloat().coerceIn(0f, 1f)
        val motionEnergy = if (!isMoving && f < 0.001f) {
            0f
        } else {
            max(rawPhaseEnergy, velEnergy * 0.85f).coerceIn(0f, 1f)
        }

        val capsuleLeft: Float
        val capsuleRight: Float
        val capsuleThickness: Float
        val glowAlpha: Float
        val specularCoreBias: Float

        if (resolved == PaginationMotionStyle.MINIMAL_SNAP || count == 1) {
            val snappedIdx = (clampedPage + 0.5f).toInt().coerceIn(0, count - 1)
            val restStart = trackStartX + snappedIdx * (baseDotPx + gapPx)
            capsuleLeft = restStart
            capsuleRight = restStart + ACTIVE_CAPSULE_REST_DP * d
            capsuleThickness = baseDotPx
            glowAlpha = 0f
            specularCoreBias = 0f
        } else {
            val leftT = smoothstep(((f - 0.38f) / 0.62f).coerceIn(0f, 1f))
            val rightT = smoothstep((f / 0.62f).coerceIn(0f, 1f))

            val minAnchorLeft = lerp(out.slotLeft[k], out.slotLeft[next], leftT)
            val maxAnchorRight = lerp(out.slotRight[k], out.slotRight[next], rightT)
            val bridgeExpandPx = 4.5f * d * rawPhaseEnergy

            val stretchExtraPx = if (resolved == PaginationMotionStyle.PLASMA_FLARE) {
                val baseStretch = 9f * d * velEnergy
                val dirLeft = if (velocityPagesPerSec < -0.1f) baseStretch * 0.55f else 0f
                val dirRight = if (velocityPagesPerSec > 0.1f) baseStretch * 0.55f else 0f
                val plasmaBoost = 3.5f * d * rawPhaseEnergy
                capsuleLeft = (minAnchorLeft - bridgeExpandPx - dirLeft - plasmaBoost * 0.5f).coerceAtLeast(trackStartX - 8f * d)
                capsuleRight = (maxAnchorRight + bridgeExpandPx + dirRight + plasmaBoost * 0.5f).coerceAtMost(trackStartX + totalTrackW + 8f * d)
                baseStretch
            } else {
                capsuleLeft = (minAnchorLeft - bridgeExpandPx).coerceAtLeast(trackStartX - 4f * d)
                capsuleRight = (maxAnchorRight + bridgeExpandPx).coerceAtMost(trackStartX + totalTrackW + 4f * d)
                0f
            }

            capsuleThickness = if (resolved == PaginationMotionStyle.PLASMA_FLARE) {
                (DOT_SIZE_DP + 1.8f * motionEnergy) * d
            } else {
                (DOT_SIZE_DP + 0.7f * motionEnergy) * d
            }

            glowAlpha = if (resolved == PaginationMotionStyle.PLASMA_FLARE) {
                (0.22f + 0.48f * motionEnergy) + (if (stretchExtraPx > 0f) 0.08f else 0f)
            } else {
                0.18f * motionEnergy
            }

            val dirSign = when {
                velocityPagesPerSec > 0.15f -> 1f
                velocityPagesPerSec < -0.15f -> -1f
                f > 0.02f && f < 0.98f -> 1f
                else -> 0f
            }
            specularCoreBias = (dirSign * 0.35f * motionEnergy).coerceIn(-0.35f, 0.35f)
        }

        val isPlasma = resolved == PaginationMotionStyle.PLASMA_FLARE
        out.dotCount = count
        for (i in 0 until count) {
            val dist = abs(i - clampedPage)
            val influence = exp(-2.0 * dist * dist).toFloat()
            val dyPx = if (isPlasma && motionEnergy > 0.005f) {
                -2.8f * d * motionEnergy * influence
            } else {
                0f
            }
            val radiusPx = baseDotPx * 0.5f * (1f + if (isPlasma) 0.48f * motionEnergy * influence else 0.22f * motionEnergy * influence)
            val accentMix = if (resolved == PaginationMotionStyle.MINIMAL_SNAP) 0f else (0.75f * influence * motionEnergy).coerceIn(0f, 1f)
            val alpha = if (isPlasma) (0.45f + 0.50f * influence * motionEnergy).coerceIn(0.45f, 1f) else 1f
            out.dotX[i] = out.slotCenter[i]
            out.dotYOffset[i] = dyPx
            out.dotRadius[i] = radiusPx
            out.dotAccentMix[i] = accentMix
            out.dotAlpha[i] = alpha
        }

        var dCount = 0
        if (isPlasma && motionEnergy >= 0.04f) {
            val travelDir = if (velocityPagesPerSec < -0.05f) -1f else 1f
            val tailX = if (travelDir >= 0f) capsuleLeft else capsuleRight
            for (j in 0 until 4) {
                val frac = (j + 1) / 4f
                val spacing = (5.5f + j * 4.5f) * d
                val dx = -travelDir * spacing * (0.4f + 0.6f * motionEnergy)
                val dy = sin(PI * (f + j * 0.19)).toFloat() * 2.2f * d * motionEnergy
                val r = (1.8f - j * 0.30f).coerceAtLeast(0.7f) * d * (0.55f + 0.45f * motionEnergy)
                val a = (1f - frac * 0.72f) * 0.62f * motionEnergy
                out.dropletX[dCount] = tailX + dx
                out.dropletYOffset[dCount] = dy
                out.dropletRadius[dCount] = r
                out.dropletAlpha[dCount] = a
                dCount++
            }
        }
        out.dropletCount = dCount

        out.totalTrackWidth = totalTrackW
        out.capsuleLeft = capsuleLeft
        out.capsuleRight = max(capsuleLeft + baseDotPx, capsuleRight)
        out.capsuleThickness = capsuleThickness
        out.glowAlpha = glowAlpha.coerceIn(0f, 0.85f)
        out.specularCoreBias = specularCoreBias
        out.motionEnergy = motionEnergy
    }

    fun computeFrame(
        continuousPage: Float,
        count: Int,
        viewWidth: Float,
        density: Float,
        style: PaginationMotionStyle,
        tier: PerformanceTier,
        velocityPagesPerSec: Float,
        isMoving: Boolean
    ): PaginationRenderFrame {
        val buf = PaginationRenderBuffer(count.coerceAtLeast(1))
        computeFrameInto(buf, continuousPage, count, viewWidth, density, style, tier, velocityPagesPerSec, isMoving)
        val dots = List(buf.dotCount) { i ->
            PaginationDotFrame(buf.dotX[i], buf.dotYOffset[i], buf.dotRadius[i], buf.dotAccentMix[i], buf.dotAlpha[i])
        }
        val droplets = List(buf.dropletCount) { j ->
            PaginationWakeDroplet(buf.dropletX[j], buf.dropletYOffset[j], buf.dropletRadius[j], buf.dropletAlpha[j])
        }
        return PaginationRenderFrame(
            totalTrackWidth = buf.totalTrackWidth,
            capsuleLeft = buf.capsuleLeft,
            capsuleRight = buf.capsuleRight,
            capsuleThickness = buf.capsuleThickness,
            glowAlpha = buf.glowAlpha,
            specularCoreBias = buf.specularCoreBias,
            motionEnergy = buf.motionEnergy,
            resolvedStyle = buf.resolvedStyle,
            dots = dots,
            droplets = droplets
        )
    }

    private fun smoothstep(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun lerp(start: Float, end: Float, t: Float): Float =
        start + (end - start) * t.coerceIn(0f, 1f)
}
