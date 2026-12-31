package ai.openbot.satellite.feature.ambient

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import kotlin.math.max

/**
 * Zero-Compose hardware-accelerated card background implementing UI_SPEC_M2 Section 3.3:
 * - 24 dp rounded obsidian surface fill blending unfocused -> focused vertical gradient
 * - 1.5 dp centered top specular accent catch (zero blur cost, visible on all tiers)
 * - 1 dp diagonal directional hairline stroke
 * - Tier-2-only subtle radial under-glow aura beneath the focused card
 */
class OrbitCardDrawable(
    private val density: Float
) : Drawable() {

    private val cornerRadiusPx = 24f * density
    private val hairlineStrokePx = max(1f, density * 0.85f)
    private val specularThicknessPx = 1.5f * density
    private val glowHeightPx = 28f * density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = hairlineStrokePx
    }
    private val specularPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val cardRect = RectF()
    private val strokeRect = RectF()
    private val specularRect = RectF()
    private val glowRect = RectF()

    private var accentArgb: Int = AccentPreset.DEFAULT.primaryArgb
    private var glowArgb: Int = AccentPreset.DEFAULT.glowArgb
    private var overrideAlertArgb: Int? = null
    private var focusFraction: Float = 0f
    private var nightDim: Boolean = false
    private var enableTier2Glow: Boolean = false
    private var shadersDirty: Boolean = true

    private var lastWidth: Int = -1
    private var lastHeight: Int = -1

    fun updateStyle(
        accentArgb: Int,
        glowArgb: Int,
        focusFraction: Float,
        nightDim: Boolean,
        enableTier2Glow: Boolean,
        overrideAlertArgb: Int? = null
    ) {
        val clampedFocus = focusFraction.coerceIn(0f, 1f)
        val changed =
            this.accentArgb != accentArgb ||
                this.glowArgb != glowArgb ||
                this.nightDim != nightDim ||
                this.enableTier2Glow != enableTier2Glow ||
                this.overrideAlertArgb != overrideAlertArgb ||
                kotlin.math.abs(this.focusFraction - clampedFocus) > 0.005f
        if (!changed) return

        this.accentArgb = accentArgb
        this.glowArgb = glowArgb
        this.focusFraction = clampedFocus
        this.nightDim = nightDim
        this.enableTier2Glow = enableTier2Glow
        this.overrideAlertArgb = overrideAlertArgb
        this.shadersDirty = true
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        shadersDirty = true
    }

    private fun rebuildShadersIfNeeded() {
        val w = bounds.width()
        val h = bounds.height()
        if (!shadersDirty && w == lastWidth && h == lastHeight) return
        if (w <= 0 || h <= 0) return

        lastWidth = w
        lastHeight = h
        shadersDirty = false

        val l = bounds.left.toFloat()
        val t = bounds.top.toFloat()
        val r = bounds.right.toFloat()
        val b = bounds.bottom.toFloat()

        cardRect.set(l, t, r, b)
        val halfStroke = hairlineStrokePx * 0.5f
        strokeRect.set(l + halfStroke, t + halfStroke, r - halfStroke, b - halfStroke)

        val effectiveAccent = overrideAlertArgb ?: accentArgb
        val fillAlphaScale = if (nightDim) 0.55f else 1.0f

        val topUnfocused = ColorMath.scaleAlpha(AmbientColors.CARD_UNFOCUSED, fillAlphaScale)
        val topFocused = ColorMath.scaleAlpha(AmbientColors.CARD_FOCUSED_TOP, fillAlphaScale)
        val botFocused = ColorMath.scaleAlpha(AmbientColors.CARD_FOCUSED_BOTTOM, fillAlphaScale)

        val topColor = ColorMath.lerpArgb(topUnfocused, topFocused, focusFraction)
        val botColor = ColorMath.lerpArgb(topUnfocused, botFocused, focusFraction)
        fillPaint.shader = LinearGradient(l, t, l, b, topColor, botColor, Shader.TileMode.CLAMP)

        val focusedBorderTop = ColorMath.lerpArgb(
            AmbientColors.BORDER_HAIRLINE_FOCUSED_WHITE,
            ColorMath.withAlphaFraction(effectiveAccent, 0.55f),
            0.35f
        )
        val borderTop = ColorMath.lerpArgb(
            AmbientColors.BORDER_HAIRLINE_BASE,
            focusedBorderTop,
            focusFraction
        )
        val borderBottom = AmbientColors.BORDER_HAIRLINE_BASE
        strokePaint.shader = LinearGradient(l, t, r, b, borderTop, borderBottom, Shader.TileMode.CLAMP)

        val specWidth = (r - l) * 0.42f
        val specLeft = l + ((r - l) - specWidth) * 0.5f
        val specRight = specLeft + specWidth
        specularRect.set(specLeft, t, specRight, t + specularThicknessPx)
        val specPeak = if (overrideAlertArgb != null) 0.85f else if (nightDim) 0.40f else 0.65f
        val specCenter = ColorMath.withAlphaFraction(effectiveAccent, specPeak * focusFraction.coerceAtLeast(if (overrideAlertArgb != null) 0.7f else 0f))
        specularPaint.shader = LinearGradient(
            specLeft,
            t,
            specRight,
            t,
            intArrayOf(0x00000000, specCenter, 0x00000000),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )

        val glowW = (r - l) * 0.75f
        val cx = (l + r) * 0.5f
        val cy = b + glowHeightPx * 0.25f
        glowRect.set(cx - glowW * 0.5f, cy - glowHeightPx * 0.5f, cx + glowW * 0.5f, cy + glowHeightPx * 0.5f)
        val glowPeak = (if (nightDim) 0.08f else 0.16f) * focusFraction
        val glowColor = ColorMath.withAlphaFraction(overrideAlertArgb ?: glowArgb, glowPeak)
        glowPaint.shader = RadialGradient(
            cx,
            cy,
            max(1f, glowW * 0.5f),
            glowColor,
            0x00000000,
            Shader.TileMode.CLAMP
        )
    }

    override fun draw(canvas: Canvas) {
        rebuildShadersIfNeeded()
        if (bounds.width() <= 0 || bounds.height() <= 0) return

        if (enableTier2Glow && focusFraction > 0.05f) {
            canvas.save()
            canvas.scale(1f, (glowRect.height() / max(1f, glowRect.width())), glowRect.centerX(), glowRect.centerY())
            canvas.drawCircle(glowRect.centerX(), glowRect.centerY(), glowRect.width() * 0.5f, glowPaint)
            canvas.restore()
        }

        canvas.drawRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, fillPaint)
        canvas.drawRoundRect(strokeRect, cornerRadiusPx, cornerRadiusPx, strokePaint)

        if (focusFraction > 0.15f || overrideAlertArgb != null) {
            canvas.drawRect(specularRect, specularPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
        specularPaint.alpha = alpha
        glowPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
        specularPaint.colorFilter = colorFilter
        glowPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
