package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.PerformanceTier
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import kotlin.math.max

/**
 * Tier-scaled hardware-Canvas bottom carousel pagination indicator.
 *
 * - `MINIMAL_SNAP` (`TIER_0`): crisp discrete pill snap, zero motion extras.
 * - `LIQUID_WORM` (`TIER_1`): constant-width elastic worm capsule stretching smoothly across nodes.
 * - `PLASMA_FLARE` (`TIER_2`): elastic plasma capsule with specular core shift, magnetic dot wave,
 *   trailing wake droplets, ambient glow aura, and a `220 ms` expanding arrival flare ring on settle.
 *
 * Zero object allocations inside [onDraw]. Runs a `Choreographer` callback ONLY during
 * the `220 ms` snap-landing flare ring, detaching immediately afterwards (`0 Hz` idle).
 */
class OrbitPaginationIndicatorView(
    context: Context
) : View(context) {

    private val density = resources.displayMetrics.density
    private val choreographer = Choreographer.getInstance()

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val capsulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dropletPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val flareRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }

    private val capsuleRect = RectF()
    private val glowRect = RectF()
    private val flareRect = RectF()
    private val shaderMatrix = Matrix()

    private var lastAccentArgb = 0
    private var capsuleShader: LinearGradient? = null
    private var glowShader: RadialGradient? = null

    private var continuousPage: Float = 0f
    private var itemCount: Int = 0
    private var velocityPagesPerSec: Float = 0f
    private var isCarouselMoving: Boolean = false
    private var accentArgb: Int = AccentPreset.DEFAULT.primaryArgb
    private var style: PaginationMotionStyle = PaginationMotionStyle.AUTO_BY_TIER
    private var tier: PerformanceTier = PerformanceTier.TIER_1_BALANCED
    private var targetFps: Int = 30

    private var isFlareActive: Boolean = false
    private var flareStartMs: Long = 0L
    private var lastFlareFrameNanos: Long = 0L
    private var flareState: PaginationFlareState = PaginationFlareState(false, 1f, 0f, 0f)

    // Pre-allocated render buffer to keep onDraw strictly GC-free.
    private val renderBuffer = PaginationRenderBuffer(16)
    private var activeTouchPageIndex: Int = -1

    var onPageTappedOrScrubbed: ((index: Int) -> Unit)? = null

    private val flareFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isFlareActive) return
            val elapsedMs = SystemClock.elapsedRealtime() - flareStartMs
            val next = PaginationIndicatorMath.computeFlareState(elapsedMs)
            if (!next.active) {
                flareState = next
                stopFlareLoop()
                invalidate()
                return
            }
            if (AnimationFramePacer.shouldRenderFrame(frameTimeNanos, lastFlareFrameNanos, targetFps)) {
                lastFlareFrameNanos = frameTimeNanos
                flareState = next
                invalidate()
            }
            if (isFlareActive) {
                choreographer.postFrameCallback(this)
            }
        }
    }

    init {
        isClickable = true
        contentDescription = "Carousel page indicator"
    }

    fun configure(
        style: PaginationMotionStyle,
        tier: PerformanceTier,
        accentArgb: Int,
        targetFps: Int
    ) {
        val changed =
            this.style != style ||
                this.tier != tier ||
                this.accentArgb != accentArgb ||
                this.targetFps != targetFps
        this.style = style
        this.tier = tier
        this.accentArgb = accentArgb
        this.targetFps = targetFps.coerceIn(15, 120)
        if (changed) {
            ensureUnitShaders()
            invalidate()
        }
    }

    fun updateProgress(
        continuousPage: Float,
        count: Int,
        velocityPagesPerSec: Float,
        isMoving: Boolean,
        accentArgb: Int = this.accentArgb
    ) {
        this.continuousPage = continuousPage
        this.itemCount = count.coerceAtLeast(0)
        this.velocityPagesPerSec = velocityPagesPerSec
        this.isCarouselMoving = isMoving
        if (this.accentArgb != accentArgb) {
            this.accentArgb = accentArgb
            ensureUnitShaders()
        }
        renderBuffer.ensureCapacity(this.itemCount)
        invalidate()
    }

    fun triggerSnapArrivalFlare() {
        val resolved = style.resolveForTier(tier)
        if (resolved != PaginationMotionStyle.PLASMA_FLARE || itemCount <= 1) {
            return
        }
        flareStartMs = SystemClock.elapsedRealtime()
        lastFlareFrameNanos = 0L
        flareState = PaginationIndicatorMath.computeFlareState(0L)
        if (!isFlareActive) {
            isFlareActive = true
            choreographer.postFrameCallback(flareFrameCallback)
        }
        invalidate()
    }

    private fun stopFlareLoop() {
        if (!isFlareActive) return
        isFlareActive = false
        choreographer.removeFrameCallback(flareFrameCallback)
    }

    private fun ensureUnitShaders() {
        if (lastAccentArgb == accentArgb && capsuleShader != null && glowShader != null) return
        lastAccentArgb = accentArgb
        val brightCore = ColorMath.lerpArgb(accentArgb, AmbientColors.TEXT_ACTIVE_PEAK, 0.72f)
        capsuleShader = LinearGradient(
            0f,
            0f,
            1f,
            0f,
            intArrayOf(accentArgb, brightCore, accentArgb),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        glowShader = RadialGradient(
            0f,
            0f,
            1f,
            ColorMath.withAlphaFraction(accentArgb, 0.65f),
            0x00000000,
            Shader.TileMode.CLAMP
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (itemCount <= 1) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val trackW = PaginationIndicatorMath.computeTotalTrackWidthPx(itemCount, density)
                val pad = 28f * density
                val left = (width - trackW) * 0.5f - pad
                val right = (width + trackW) * 0.5f + pad
                if (event.x in left..right) {
                    val idx = PaginationIndicatorMath.mapTouchXToPageIndex(event.x, width.toFloat(), itemCount, density)
                    if (idx != activeTouchPageIndex) {
                        activeTouchPageIndex = idx
                        onPageTappedOrScrubbed?.invoke(idx)
                    }
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                activeTouchPageIndex = -1
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                activeTouchPageIndex = -1
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        if (itemCount <= 1 || width <= 0 || height <= 0) return
        ensureUnitShaders()

        PaginationIndicatorMath.computeFrameInto(
            out = renderBuffer,
            continuousPage = continuousPage,
            count = itemCount,
            viewWidth = width.toFloat(),
            density = density,
            style = style,
            tier = tier,
            velocityPagesPerSec = velocityPagesPerSec,
            isMoving = isCarouselMoving
        )

        val cy = height * 0.5f
        val capsuleRadius = renderBuffer.capsuleThickness * 0.5f

        // 1. Resting & magnetically lifted inactive dots.
        for (i in 0 until renderBuffer.dotCount) {
            val blendedColor = ColorMath.lerpArgb(AmbientColors.DOT_INACTIVE, accentArgb, renderBuffer.dotAccentMix[i])
            dotPaint.color = ColorMath.scaleAlpha(blendedColor, renderBuffer.dotAlpha[i])
            canvas.drawCircle(renderBuffer.dotX[i], cy + renderBuffer.dotYOffset[i], renderBuffer.dotRadius[i], dotPaint)
        }

        // 2. Plasma ambient halo beneath/around moving active capsule.
        val cx = (renderBuffer.capsuleLeft + renderBuffer.capsuleRight) * 0.5f
        val span = max(1f, renderBuffer.capsuleRight - renderBuffer.capsuleLeft)
        val gShader = glowShader
        if (gShader != null && renderBuffer.glowAlpha > 0.01f) {
            val rx = span * 0.72f + 10f * density
            val ry = renderBuffer.capsuleThickness * 1.9f + 4f * density
            shaderMatrix.setScale(rx, ry)
            shaderMatrix.postTranslate(cx, cy)
            gShader.setLocalMatrix(shaderMatrix)
            glowPaint.shader = gShader
            glowPaint.alpha = (renderBuffer.glowAlpha.coerceIn(0f, 1f) * 255f).toInt()
            glowRect.set(cx - rx, cy - ry, cx + rx, cy + ry)
            canvas.drawOval(glowRect, glowPaint)
        }

        // 3. Trailing micro-droplet wake (PLASMA_FLARE during motion only).
        for (i in 0 until renderBuffer.dropletCount) {
            dropletPaint.color = ColorMath.withAlphaFraction(accentArgb, renderBuffer.dropletAlpha[i])
            canvas.drawCircle(renderBuffer.dropletX[i], cy + renderBuffer.dropletYOffset[i], renderBuffer.dropletRadius[i], dropletPaint)
        }

        // 4. Active worm/plasma capsule with velocity-shifted specular core.
        capsuleRect.set(
            renderBuffer.capsuleLeft,
            cy - capsuleRadius,
            renderBuffer.capsuleRight,
            cy + capsuleRadius
        )
        val cShader = capsuleShader
        if (renderBuffer.resolvedStyle == PaginationMotionStyle.PLASMA_FLARE && cShader != null && renderBuffer.motionEnergy > 0.02f) {
            val coreShiftPx = renderBuffer.specularCoreBias * span * 0.5f
            shaderMatrix.setScale(span, 1f)
            shaderMatrix.postTranslate(renderBuffer.capsuleLeft + coreShiftPx, 0f)
            cShader.setLocalMatrix(shaderMatrix)
            capsulePaint.shader = cShader
            capsulePaint.alpha = 255
        } else {
            capsulePaint.shader = null
            capsulePaint.color = accentArgb
            capsulePaint.alpha = 255
        }
        canvas.drawRoundRect(capsuleRect, capsuleRadius, capsuleRadius, capsulePaint)

        // 5. Snap-arrival expanding ring flare (220 ms auto-cutoff -> 0 Hz).
        if (flareState.active && flareState.alpha > 0.01f) {
            val extraPx = flareState.extraRadiusDp * density
            flareRect.set(
                capsuleRect.left - extraPx,
                capsuleRect.top - extraPx * 0.55f,
                capsuleRect.right + extraPx,
                capsuleRect.bottom + extraPx * 0.55f
            )
            flareRingPaint.color = ColorMath.withAlphaFraction(accentArgb, flareState.alpha)
            val ringR = (flareRect.height() * 0.5f)
            canvas.drawRoundRect(flareRect, ringR, ringR, flareRingPaint)
        }
    }

    override fun onDetachedFromWindow() {
        stopFlareLoop()
        super.onDetachedFromWindow()
    }
}
