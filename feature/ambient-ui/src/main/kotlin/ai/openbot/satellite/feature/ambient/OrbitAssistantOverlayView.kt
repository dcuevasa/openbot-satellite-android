package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.PerformanceTier
import ai.openbot.satellite.core.contracts.VisualTuningConfig
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Full-width active assistant stage implementing the "Orbit Horizon" choreography
 * (UI_SPEC_M2 Section 5).
 *
 * Strictly `View.GONE` at `IDLE` / `OFFLINE_DEGRADED` with zero scheduled
 * Choreographer callbacks (`0 Hz`). Uses pre-allocated paints/paths/particle
 * buffers so `onDraw()` performs zero allocations.
 */
class OrbitAssistantOverlayView(
    context: Context
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val choreographer = Choreographer.getInstance()

    private val topBar = LinearLayout(context)
    private val bottomStage = LinearLayout(context)
    private val horizonCanvas = HorizonWaveformView(context)
    private val eyebrowView: TextView
    private val transcriptView: TextView
    private val subStatusView: TextView
    private val diagHudView: TextView
    private val statesToggleBtn: TextView
    private val statesStrip: LinearLayout
    private val cancelBtn: TextView

    private var ambientState: OrbitAmbientState = OrbitAmbientState.IDLE
    private var tuning: VisualTuningConfig = VisualTuningConfig.forTier(PerformanceTier.TIER_1_BALANCED)
    private var accentPreset: AccentPreset = AccentPreset.DEFAULT
    private var currentDrift: BurnInOffsetPx = BurnInOffsetPx(0, 0, 0, 0)

    private var isChoreographerActive = false
    private var isDemoWalkthroughRunning = false
    private var demoStartedElapsedMs = 0L
    private var lastFrameNanos = 0L
    private var animStartElapsedMs = 0L
    private var rmsLevel = 0.25f
    private var useLiveMicRms = false

    private val frameTimestamps = LongArray(16)
    private var frameSampleCount = 0
    private var frameSampleHead = 0
    private var measuredFps = 0f

    private val scheduledRunnables = mutableListOf<Runnable>()

    var onStatePresented: ((OrbitAmbientState, String?) -> Unit)? = null
    var onDemoTurnCompleted: ((prompt: String, answer: String) -> Unit)? = null
    var onRequestDismissToIdle: (() -> Unit)? = null
    var onUserDismissedOverlay: (() -> Unit)? = null
    var onManualStateSelected: ((OrbitAmbientState) -> Unit)? = null

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isChoreographerActive) return
            val targetFps = tuning.activeAnimationFps
            if (AnimationFramePacer.shouldRenderFrame(frameTimeNanos, lastFrameNanos, targetFps)) {
                lastFrameNanos = frameTimeNanos
                recordFrameTimestamp(frameTimeNanos)
                val elapsedSec = (SystemClock.elapsedRealtime() - animStartElapsedMs) / 1000f
                val env = computeEnvelope(elapsedSec)
                horizonCanvas.step(elapsedSec, env, ambientState, tuning.tier, accentPreset.primaryArgb)
                updateDiagnosticsHud()
            }
            if (isChoreographerActive) {
                choreographer.postFrameCallback(this)
            }
        }
    }

    init {
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        setBackgroundColor(AmbientColors.SCRIM_MODAL)

        setOnClickListener {
            if (ambientState != OrbitAmbientState.IDLE && ambientState != OrbitAmbientState.OFFLINE_DEGRADED) {
                cancelAllAndReturnToIdle(fromUser = true)
            }
        }

        topBar.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(28), dp(16), dp(28), dp(8))
        }

        diagHudView = TextView(context).apply {
            textSize = 11f
            fontFeatureSettings = "tnum"
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(AmbientColors.TEXT_SECONDARY)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = pillDrawable(0xCC0D121B.toInt(), AmbientColors.BORDER_HAIRLINE_BASE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        statesToggleBtn = makePill("▾ States") {
            statesStrip.visibility = if (statesStrip.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }.apply {
            contentDescription = "Toggle voice state stepper"
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(10)
            }
        }

        val spacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        cancelBtn = makePill("✕ Cancel") {
            cancelAllAndReturnToIdle(fromUser = true)
        }.apply {
            contentDescription = "Cancel active voice session"
        }

        topBar.addView(diagHudView)
        topBar.addView(statesToggleBtn)
        topBar.addView(spacer)
        topBar.addView(cancelBtn)

        statesStrip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(20), dp(4), dp(20), dp(4))
        }
        val stateItems = listOf(
            "Idle 0Hz" to OrbitAmbientState.IDLE,
            "Listen" to OrbitAmbientState.LISTENING,
            "Think" to OrbitAmbientState.THINKING,
            "Speak" to OrbitAmbientState.SPEAKING,
            "Announce" to OrbitAmbientState.ANNOUNCING,
            "Error" to OrbitAmbientState.ERROR_TRANSIENT,
            "Offline" to OrbitAmbientState.OFFLINE_DEGRADED
        )
        stateItems.forEachIndexed { idx, (label, st) ->
            val chip = makePill(label) {
                clearDemoTimers()
                isDemoWalkthroughRunning = false
                useLiveMicRms = false
                if (st == OrbitAmbientState.IDLE || st == OrbitAmbientState.OFFLINE_DEGRADED) {
                    onManualStateSelected?.invoke(st)
                    hideToIdle()
                } else {
                    val sample = when (st) {
                        OrbitAmbientState.LISTENING -> "“What’s on my afternoon schedule?”"
                        OrbitAmbientState.THINKING -> "Working on it…"
                        OrbitAmbientState.SPEAKING -> "Architecture Review starts at 16:00. Your room battery hub is plugged in at 80% and cool."
                        OrbitAmbientState.ANNOUNCING -> "Front door motion detected near the porch."
                        OrbitAmbientState.ERROR_TRANSIENT -> "Gateway offline — local commands ready"
                        else -> ""
                    }
                    showState(st, sample, subHint = if (st == OrbitAmbientState.SPEAKING) "Tap anywhere to stop" else "Tap to dismiss")
                    onManualStateSelected?.invoke(st)
                    if (st == OrbitAmbientState.ERROR_TRANSIENT) {
                        scheduleStep(2_500L) { cancelAllAndReturnToIdle() }
                    }
                }
            }
            statesStrip.addView(
                chip,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) marginStart = dp(6)
                }
            )
        }

        val topStack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(statesStrip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        addView(topStack, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        bottomStage.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(40), dp(12), dp(40), dp(22))
        }

        eyebrowView = TextView(context).apply {
            textSize = 11.5f
            letterSpacing = 0.12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(accentPreset.primaryArgb)
            gravity = Gravity.CENTER
        }
        transcriptView = TextView(context).apply {
            textSize = 21f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(AmbientColors.TEXT_ACTIVE_PEAK)
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(6), dp(12), dp(4))
        }
        subStatusView = TextView(context).apply {
            textSize = 12.5f
            setTextColor(AmbientColors.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(10))
        }

        bottomStage.addView(eyebrowView)
        bottomStage.addView(transcriptView)
        bottomStage.addView(subStatusView)
        bottomStage.addView(
            horizonCanvas,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(104))
        )

        addView(
            bottomStage,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )
    }

    fun applySafeInsets(insets: SafeInsetsPx) {
        topBar.setPadding(insets.left, insets.top, insets.right, dp(8))
        bottomStage.setPadding(insets.left + dp(12), dp(12), insets.right + dp(12), insets.bottom + dp(6))
    }

    fun applyConfig(tuning: VisualTuningConfig, accent: AccentPreset, drift: BurnInOffsetPx) {
        this.tuning = tuning
        this.accentPreset = accent
        this.currentDrift = drift
        horizonCanvas.setAccentAndTier(accent.primaryArgb, tuning.tier)
        updateDiagnosticsHud()
    }

    fun setAudioRms(level: Float) {
        useLiveMicRms = true
        rmsLevel = level.coerceIn(0f, 1f)
    }

    fun isOverlayActive(): Boolean =
        visibility == View.VISIBLE && ambientState != OrbitAmbientState.IDLE && ambientState != OrbitAmbientState.OFFLINE_DEGRADED

    fun showState(
        state: OrbitAmbientState,
        displayText: String? = null,
        subHint: String? = null
    ) {
        if (state == OrbitAmbientState.IDLE || state == OrbitAmbientState.OFFLINE_DEGRADED) {
            hideToIdle()
            return
        }

        ambientState = state
        visibility = View.VISIBLE
        animStartElapsedMs = SystemClock.elapsedRealtime()
        val eyebrowLabel = when (state) {
            OrbitAmbientState.WAKE_DETECTED -> "ORBIT WAKE"
            OrbitAmbientState.LISTENING -> "LISTENING"
            OrbitAmbientState.THINKING -> "THINKING"
            OrbitAmbientState.SPEAKING -> "SPEAKING"
            OrbitAmbientState.ANNOUNCING -> "ANNOUNCEMENT"
            OrbitAmbientState.ERROR_TRANSIENT -> "TURN ERROR"
            else -> "ORBIT"
        }
        val stateColor = when (state) {
            OrbitAmbientState.THINKING -> AmbientColors.STATE_THINKING
            OrbitAmbientState.SPEAKING, OrbitAmbientState.ANNOUNCING -> AmbientColors.STATE_SPEAKING
            OrbitAmbientState.ERROR_TRANSIENT -> AmbientColors.STATE_CRITICAL
            else -> accentPreset.primaryArgb
        }
        eyebrowView.text = eyebrowLabel
        eyebrowView.setTextColor(stateColor)
        transcriptView.text = displayText.orEmpty()
        subStatusView.text = subHint ?: when (state) {
            OrbitAmbientState.LISTENING -> "Speak naturally • Tap anywhere to cancel"
            OrbitAmbientState.THINKING -> "Routing request • Tap to cancel"
            OrbitAmbientState.SPEAKING, OrbitAmbientState.ANNOUNCING -> "Tap anywhere to interrupt"
            OrbitAmbientState.ERROR_TRANSIENT -> "Returning to 0 Hz rest"
            else -> ""
        }
        cancelBtn.text = if (state == OrbitAmbientState.SPEAKING || state == OrbitAmbientState.ANNOUNCING) "■ Stop" else "✕ Cancel"

        updateDiagnosticsHud()
        startChoreographerIfNeeded()
        onStatePresented?.invoke(state, displayText)
    }

    /**
     * Runs the self-contained 8.0 s Milestone 2 Orbit Horizon walkthrough:
     * WAKE_DETECTED (0.2s) -> LISTENING (2.6s) -> THINKING (1.5s) -> SPEAKING (3.2s) -> 0 Hz IDLE.
     */
    fun startDemoWalkthrough() {
        clearDemoTimers()
        isDemoWalkthroughRunning = true
        useLiveMicRms = false
        demoStartedElapsedMs = SystemClock.elapsedRealtime()

        val prompt = "What’s on my afternoon schedule?"
        val answer = "Architecture Review starts at 16:00. Device health is nominal and USB-powered at 80%."

        showState(OrbitAmbientState.WAKE_DETECTED, "Listening…", "Orbit Horizon active • demo turn")

        scheduleStep(200L) {
            showState(OrbitAmbientState.LISTENING, "“What’s on my…”", "Streaming synthetic mic envelope")
        }
        scheduleStep(1_000L) {
            showState(OrbitAmbientState.LISTENING, "“What’s on my afternoon…”", "Streaming synthetic mic envelope")
        }
        scheduleStep(1_800L) {
            showState(OrbitAmbientState.LISTENING, "“$prompt”", "End-of-speech gate active")
        }
        scheduleStep(2_800L) {
            showState(OrbitAmbientState.THINKING, "Working on it…", "“$prompt”")
        }
        scheduleStep(4_300L) {
            showState(OrbitAmbientState.SPEAKING, answer, "Tap anywhere to interrupt")
        }
        scheduleStep(7_500L) {
            isDemoWalkthroughRunning = false
            onDemoTurnCompleted?.invoke(prompt, answer)
            hideToIdle()
            onRequestDismissToIdle?.invoke()
        }
    }

    fun cancelAllAndReturnToIdle(fromUser: Boolean = false) {
        clearDemoTimers()
        isDemoWalkthroughRunning = false
        val wasActive = ambientState != OrbitAmbientState.IDLE && ambientState != OrbitAmbientState.OFFLINE_DEGRADED
        hideToIdle()
        if (fromUser && wasActive) {
            onUserDismissedOverlay?.invoke()
        }
        onRequestDismissToIdle?.invoke()
    }

    fun hideToIdle() {
        clearDemoTimers()
        stopChoreographer()
        ambientState = OrbitAmbientState.IDLE
        isDemoWalkthroughRunning = false
        useLiveMicRms = false
        measuredFps = 0f
        frameSampleCount = 0
        frameSampleHead = 0
        lastFrameNanos = 0L
        statesStrip.visibility = View.GONE
        visibility = View.GONE
    }

    private fun startChoreographerIfNeeded() {
        if (isChoreographerActive) return
        isChoreographerActive = true
        lastFrameNanos = 0L
        frameSampleCount = 0
        frameSampleHead = 0
        choreographer.postFrameCallback(frameCallback)
    }

    private fun stopChoreographer() {
        if (!isChoreographerActive) return
        isChoreographerActive = false
        choreographer.removeFrameCallback(frameCallback)
    }

    private fun scheduleStep(delayMs: Long, action: () -> Unit) {
        val r = Runnable { action() }
        scheduledRunnables.add(r)
        mainHandler.postDelayed(r, delayMs)
    }

    private fun clearDemoTimers() {
        for (r in scheduledRunnables) {
            mainHandler.removeCallbacks(r)
        }
        scheduledRunnables.clear()
    }

    private fun computeEnvelope(elapsedSec: Float): Float = when (ambientState) {
        OrbitAmbientState.WAKE_DETECTED -> (elapsedSec / 0.18f).coerceIn(0f, 1f)
        OrbitAmbientState.LISTENING -> {
            if (useLiveMicRms) {
                (0.10f + rmsLevel * 0.90f).coerceIn(0.10f, 1f)
            } else {
                val synth = 0.42f + 0.36f * abs(sin(elapsedSec * 5.2f)) * (0.65f + 0.35f * sin(elapsedSec * 1.9f))
                max(rmsLevel, synth).coerceIn(0.15f, 1f)
            }
        }
        OrbitAmbientState.THINKING -> 0.50f
        OrbitAmbientState.SPEAKING, OrbitAmbientState.ANNOUNCING -> {
            (0.45f + 0.42f * abs(sin(elapsedSec * 6.4f + 0.4f)) * abs(cos(elapsedSec * 2.1f))).coerceIn(0.20f, 1f)
        }
        OrbitAmbientState.ERROR_TRANSIENT -> exp(-elapsedSec * 5.0f).coerceIn(0f, 1f)
        else -> 0f
    }

    private fun recordFrameTimestamp(frameTimeNanos: Long) {
        val n = frameTimestamps.size
        if (frameSampleCount < n) {
            frameTimestamps[frameSampleCount] = frameTimeNanos
            frameSampleCount++
        } else {
            System.arraycopy(frameTimestamps, 1, frameTimestamps, 0, n - 1)
            frameTimestamps[n - 1] = frameTimeNanos
        }
        measuredFps = AnimationFramePacer.computeMeasuredFps(frameTimestamps, frameSampleCount)
    }

    private fun updateDiagnosticsHud() {
        val fpsText = String.format(java.util.Locale.US, "%.1f", measuredFps)
        val tierShort = "T${tuning.tier.ordinal} (${tuning.activeAnimationFps}fps)"
        val driftText = "(${if (currentDrift.dx >= 0) "+" else ""}${currentDrift.dx}, ${if (currentDrift.dy >= 0) "+" else ""}${currentDrift.dy}) px"
        diagHudView.text = "State: ${ambientState.name} • Draw: $fpsText fps • Tier: $tierShort • Drift: $driftText"
    }

    private fun makePill(label: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(AmbientColors.TEXT_PRIMARY)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = pillDrawable(AmbientColors.SURFACE_CHIP, AmbientColors.BORDER_HAIRLINE_BASE)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun pillDrawable(fillArgb: Int, strokeArgb: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f * density
            setColor(fillArgb)
            setStroke(max(1, (density * 0.85f).toInt()), strokeArgb)
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    override fun onDetachedFromWindow() {
        clearDemoTimers()
        stopChoreographer()
        super.onDetachedFromWindow()
    }

    /**
     * Zero-allocation Canvas renderer for the Orbit Horizon line, waveform,
     * comet pulse, and Tier-2 pooled micro-particles.
     */
    private class HorizonWaveformView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 2.6f * density
        }
        private val secondaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 1.8f * density
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 4f * density
        }

        private val pathPrimary = Path()
        private val pathSecondary = Path()
        private val pathTertiary = Path()

        // Pre-allocated pool for Tier-2 16 micro-particles (zero per-frame GC).
        private val particlePhase = FloatArray(16) { it / 16f }
        private val particleXFrac = FloatArray(16) { 0.14f + (it / 15f) * 0.72f }

        private var phaseSec = 0f
        private var envelope = 0.3f
        private var state = OrbitAmbientState.IDLE
        private var tier = PerformanceTier.TIER_1_BALANCED
        private var accentArgb = AccentPreset.DEFAULT.primaryArgb
        private var lastShaderW = -1
        private var lastShaderColor = 0

        fun setAccentAndTier(accentArgb: Int, tier: PerformanceTier) {
            this.accentArgb = accentArgb
            this.tier = tier
        }

        fun step(phaseSec: Float, envelope: Float, state: OrbitAmbientState, tier: PerformanceTier, accentArgb: Int) {
            this.phaseSec = phaseSec
            this.envelope = envelope
            this.state = state
            this.tier = tier
            this.accentArgb = accentArgb
            invalidate()
        }

        private fun activeColor(): Int = when (state) {
            OrbitAmbientState.THINKING -> AmbientColors.STATE_THINKING
            OrbitAmbientState.SPEAKING, OrbitAmbientState.ANNOUNCING -> AmbientColors.STATE_SPEAKING
            OrbitAmbientState.ERROR_TRANSIENT -> AmbientColors.STATE_CRITICAL
            else -> accentArgb
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cy = h * 0.56f
            val color = activeColor()

            if (width != lastShaderW || color != lastShaderColor) {
                lastShaderW = width
                lastShaderColor = color
                linePaint.shader = LinearGradient(
                    0f,
                    cy,
                    w,
                    cy,
                    intArrayOf(0x00000000, color, ColorMath.lerpArgb(color, 0xFFFFFFFF.toInt(), 0.35f), color, 0x00000000),
                    floatArrayOf(0f, 0.22f, 0.50f, 0.78f, 1f),
                    Shader.TileMode.CLAMP
                )
                secondaryPaint.shader = LinearGradient(
                    0f,
                    cy,
                    w,
                    cy,
                    intArrayOf(0x00000000, ColorMath.withAlphaFraction(color, 0.55f), 0x00000000),
                    floatArrayOf(0f, 0.50f, 1f),
                    Shader.TileMode.CLAMP
                )
                glowPaint.shader = RadialGradient(
                    w * 0.5f,
                    cy,
                    min(w * 0.36f, 240f * density),
                    ColorMath.withAlphaFraction(color, 0.24f),
                    0x00000000,
                    Shader.TileMode.CLAMP
                )
            }

            // Tier-2 ambient horizontal plasma halo.
            if (tier == PerformanceTier.TIER_2_HIGH_CRAFT) {
                canvas.save()
                canvas.scale(1f, 0.26f, w * 0.5f, cy)
                canvas.drawCircle(w * 0.5f, cy, min(w * 0.36f, 240f * density), glowPaint)
                canvas.restore()
            }

            when (state) {
                OrbitAmbientState.WAKE_DETECTED -> {
                    val halfSpan = min(w * 0.42f, 190f * density) * envelope
                    linePaint.strokeWidth = 2.4f * density
                    canvas.drawLine(w * 0.5f - halfSpan, cy, w * 0.5f + halfSpan, cy, linePaint)
                }
                OrbitAmbientState.THINKING -> {
                    val trackHalf = min(w * 0.32f, 130f * density)
                    secondaryPaint.color = AmbientColors.DIVIDER_SUBTLE
                    canvas.drawLine(w * 0.5f - trackHalf, cy, w * 0.5f + trackHalf, cy, secondaryPaint)
                    val cometPos = sin(phaseSec * 3.1f)
                    val cometX = w * 0.5f + trackHalf * 0.85f * cometPos
                    orbPaint.color = ColorMath.withAlphaFraction(color, 0.30f)
                    canvas.drawCircle(cometX, cy, 18f * density, orbPaint)
                    orbPaint.color = color
                    canvas.drawCircle(cometX, cy, 6f * density, orbPaint)
                    orbPaint.color = 0xFFFFFFFF.toInt()
                    canvas.drawCircle(cometX, cy, 2.5f * density, orbPaint)
                }
                OrbitAmbientState.ERROR_TRANSIENT -> {
                    val halfSpan = min(w * 0.36f, 170f * density)
                    val yOffset = sin(phaseSec * 42f) * 6f * density * envelope
                    linePaint.strokeWidth = 2.6f * density
                    canvas.drawLine(w * 0.5f - halfSpan, cy + yOffset, w * 0.5f + halfSpan, cy + yOffset, linePaint)
                }
                else -> {
                    if (tier == PerformanceTier.TIER_0_ULTRA_LIGHT) {
                        drawTier0Equalizer(canvas, w, cy, color)
                    } else {
                        val maxAmp = 32f * density * envelope
                        buildWavePath(pathPrimary, w, cy, maxAmp, freq = 3.2f, speed = 4.6f, phaseOffset = 0f)
                        linePaint.strokeWidth = 2.6f * density
                        canvas.drawPath(pathPrimary, linePaint)

                        buildWavePath(pathSecondary, w, cy, maxAmp * 0.62f, freq = 5.0f, speed = -3.4f, phaseOffset = 1.2f)
                        canvas.drawPath(pathSecondary, secondaryPaint)

                        if (tier == PerformanceTier.TIER_2_HIGH_CRAFT) {
                            buildWavePath(pathTertiary, w, cy, maxAmp * 0.42f, freq = 7.0f, speed = 6.2f, phaseOffset = 2.5f)
                            canvas.drawPath(pathTertiary, secondaryPaint)
                            orbPaint.color = ColorMath.withAlphaFraction(color, 0.25f + 0.2f * envelope)
                            canvas.drawCircle(w * 0.5f, cy, (8f + 8f * envelope) * density, orbPaint)
                            orbPaint.color = 0xFFF8FAFC.toInt()
                            canvas.drawCircle(w * 0.5f, cy, 3f * density, orbPaint)
                            drawTier2Particles(canvas, w, cy, h, color)
                        }
                    }
                }
            }
        }

        private fun drawTier0Equalizer(canvas: Canvas, w: Float, cy: Float, color: Int) {
            barPaint.color = color
            val spacing = 22f * density
            val startX = w * 0.5f - spacing * 3f
            for (i in 0 until 7) {
                val x = startX + i * spacing
                val weight = 1f - abs(i - 3) / 4.2f
                val hHalf = (4f + 24f * envelope * weight * (0.45f + 0.55f * abs(sin(phaseSec * 5f + i * 0.9f)))) * density
                canvas.drawLine(x, cy - hHalf, x, cy + hHalf, barPaint)
            }
        }

        private fun buildWavePath(
            target: Path,
            w: Float,
            cy: Float,
            amp: Float,
            freq: Float,
            speed: Float,
            phaseOffset: Float
        ) {
            target.reset()
            val startX = w * 0.08f
            val endX = w * 0.92f
            val span = endX - startX
            val steps = 40
            for (i in 0..steps) {
                val u = i / steps.toFloat()
                val x = startX + span * u
                val window = sin(u * PI.toFloat())
                val env = window * window
                val y = cy + sin(u * freq * PI.toFloat() * 2f + phaseSec * speed + phaseOffset) * amp * env
                if (i == 0) {
                    target.moveTo(x, y)
                } else {
                    target.lineTo(x, y)
                }
            }
        }

        private fun drawTier2Particles(canvas: Canvas, w: Float, cy: Float, h: Float, color: Int) {
            for (i in particlePhase.indices) {
                val p = (particlePhase[i] + phaseSec * (0.28f + (i % 3) * 0.08f)) % 1f
                val x = w * particleXFrac[i] + sin(phaseSec * 1.7f + i) * 8f * density
                val y = cy - p * (h * 0.48f) * (0.5f + 0.5f * envelope)
                val alpha = (1f - p) * 0.65f * envelope
                particlePaint.color = ColorMath.withAlphaFraction(color, alpha)
                canvas.drawCircle(x, y, (1.4f + (i % 2) * 0.9f) * density, particlePaint)
            }
        }
    }
}
