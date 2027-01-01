package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.HaEntityTileState
import ai.openbot.satellite.core.contracts.HaIntegrationLinkState
import ai.openbot.satellite.core.contracts.PerformanceTier
import ai.openbot.satellite.core.contracts.WidgetSlotConfig
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Callback bundle passed into modular cards instantiated by [OrbitCardFactory].
 */
data class OrbitCardActions(
    val onGrantMic: () -> Unit = {},
    val onRequestHomeRole: () -> Unit = {},
    val onArmKiosk: () -> Unit = {},
    val onBatteryOpt: () -> Unit = {},
    val onOpenAdmin: () -> Unit = {},
    val onToggleMicMute: () -> Unit = {},
    val onToggleNightDim: () -> Unit = {},
    val onToggleSoundEffects: () -> Unit = {},
    val onCycleTier: () -> Unit = {},
    val onSimulateWake: () -> Unit = {},
    val onSwapWakePhrase: () -> Unit = {},
    val onStepDriftNow: () -> Unit = {},
    val onOpenCustomize: () -> Unit = {},
    val onTimerSummaryChanged: (String) -> Unit = {},
    val onSoundCue: (OrbitSoundCue) -> Unit = {},
    val onHaEntityTileTapped: (entityId: String, currentIsOn: Boolean) -> Unit = { _, _ -> }
)

/**
 * View factory mapping [AmbientWidgetBlueprint] IDs to hardware-accelerated View cards.
 */
object OrbitCardFactory {
    fun createCard(
        context: Context,
        slot: WidgetSlotConfig,
        actions: OrbitCardActions
    ): BaseOrbitCardView {
        return when (AmbientWidgetRegistry.resolveBlueprintId(slot)) {
            AmbientWidgetBlueprint.BLUEPRINT_CLOCK -> ClockCardView(context, slot.slotId, slot.columnSpan)
            AmbientWidgetBlueprint.BLUEPRINT_WEATHER -> WeatherCardView(context, slot.slotId, slot.columnSpan)
            AmbientWidgetBlueprint.BLUEPRINT_LAST_ANSWER -> LastAnswerCardView(context, slot.slotId, slot.columnSpan)
            AmbientWidgetBlueprint.BLUEPRINT_TIMERS_AGENDA -> TimersAgendaCardView(
                context = context,
                slotId = slot.slotId,
                columnSpan = slot.columnSpan,
                onTimerSummaryChanged = actions.onTimerSummaryChanged,
                onSoundCue = actions.onSoundCue
            )
            AmbientWidgetBlueprint.BLUEPRINT_HEALTH -> ApplianceHealthCardView(context, slot.slotId, slot.columnSpan)
            AmbientWidgetBlueprint.BLUEPRINT_QUICK_CONTROLS -> QuickControlsCardView(
                context = context,
                slotId = slot.slotId,
                columnSpan = slot.columnSpan,
                onToggleMicMute = actions.onToggleMicMute,
                onToggleNightDim = actions.onToggleNightDim,
                onToggleSoundEffects = actions.onToggleSoundEffects,
                onCycleTier = actions.onCycleTier,
                onSimulateWake = actions.onSimulateWake,
                onSwapWakePhrase = actions.onSwapWakePhrase,
                onStepDriftNow = actions.onStepDriftNow,
                onOpenCustomize = actions.onOpenCustomize,
                onSoundCue = actions.onSoundCue
            )
            AmbientWidgetBlueprint.BLUEPRINT_PINBOARD -> PinboardNoteCardView(context, slot.slotId, slot.columnSpan)
            AmbientWidgetBlueprint.BLUEPRINT_SMART_HOME -> SmartHomeTilesCardView(
                context = context,
                slotId = slot.slotId,
                columnSpan = slot.columnSpan,
                onSoundCue = actions.onSoundCue,
                onEntityTapped = actions.onHaEntityTileTapped
            )
            else -> PinboardNoteCardView(context, slot.slotId, slot.columnSpan)
        }
    }
}

/**
 * Shared chrome container for every floating widget card in the horizontal carousel.
 */
abstract class BaseOrbitCardView(
    context: Context,
    val slotId: String,
    val columnSpan: Int
) : FrameLayout(context) {

    var currentColumnSpan: Int = columnSpan

    protected val density: Float = resources.displayMetrics.density
    protected val cardDrawable = OrbitCardDrawable(density)
    protected val bodyColumn: LinearLayout
    protected val eyebrowView: TextView
    protected val badgeView: TextView

    protected var accentPreset: AccentPreset = AccentPreset.DEFAULT
    protected var focusFraction: Float = 0f
    protected var nightDim: Boolean = false
    protected var enableTier2Glow: Boolean = false
    protected var alertBorderArgb: Int? = null
    protected var currentSlotConfig: SlotConfigMap = SlotConfigMap.fromJson("{}")

    init {
        background = cardDrawable
        clipChildren = false
        clipToPadding = false
        val padH = dp(20)
        val padV = dp(18)

        bodyColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        eyebrowView = TextView(context).apply {
            textSize = 11.5f
            letterSpacing = 0.10f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(AmbientColors.TEXT_MUTED)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        badgeView = TextView(context).apply {
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(AmbientColors.TEXT_SECONDARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(9), dp(3), dp(9), dp(3))
            background = chipDrawable(AmbientColors.SURFACE_CHIP, AmbientColors.BORDER_HAIRLINE_BASE, 999f)
        }

        headerRow.addView(eyebrowView)
        headerRow.addView(badgeView)
        bodyColumn.addView(headerRow)

        addView(
            bodyColumn,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    open fun bindSlotAndRuntime(slot: WidgetSlotConfig, runtime: OrbitWidgetRuntimeSnapshot) {
        currentColumnSpan = slot.columnSpan
        currentSlotConfig = SlotConfigMap.fromJson(slot.configJson)
        nightDim = runtime.isNightDimActive
    }

    open fun onMinuteTick(nowMs: Long = System.currentTimeMillis()) = Unit

    open fun applyFocusVisual(
        accent: AccentPreset,
        focusFraction: Float,
        nightDim: Boolean,
        enableTier2Glow: Boolean
    ) {
        this.accentPreset = accent
        this.focusFraction = focusFraction
        this.nightDim = nightDim
        this.enableTier2Glow = enableTier2Glow
        cardDrawable.updateStyle(
            accentArgb = accent.primaryArgb,
            glowArgb = accent.glowArgb,
            focusFraction = focusFraction,
            nightDim = nightDim,
            enableTier2Glow = enableTier2Glow,
            overrideAlertArgb = alertBorderArgb
        )
    }

    protected fun setBadgeText(
        label: String,
        textColor: Int = AmbientColors.TEXT_SECONDARY,
        bgColor: Int = AmbientColors.SURFACE_CHIP,
        borderColor: Int = AmbientColors.BORDER_HAIRLINE_BASE
    ) {
        badgeView.text = label
        badgeView.setTextColor(textColor)
        badgeView.background = chipDrawable(bgColor, borderColor, 999f)
    }

    protected fun makeChipButton(
        label: String,
        bgColor: Int = AmbientColors.SURFACE_CHIP,
        borderColor: Int = AmbientColors.BORDER_HAIRLINE_BASE,
        textColor: Int = AmbientColors.TEXT_PRIMARY,
        heightDp: Int = 36,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        textSize = 12f
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(textColor)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        minHeight = dp(heightDp)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = chipDrawable(bgColor, borderColor, 12f)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    protected fun chipDrawable(fillArgb: Int, strokeArgb: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(fillArgb)
            setStroke(max(1, (density * 0.85f).toInt()), strokeArgb)
        }

    protected fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    protected fun dpF(value: Float): Float = value * density
}

/**
 * Leading landscape onboarding card shown only when M1 setup is incomplete.
 */
class SetupReadinessCardView(
    context: Context,
    private val onGrantMic: () -> Unit,
    private val onRequestHomeRole: () -> Unit,
    private val onArmKiosk: () -> Unit,
    private val onBatteryOpt: () -> Unit,
    private val onOpenAdmin: () -> Unit
) : BaseOrbitCardView(context, AmbientUiDefaults.SLOT_SETUP, columnSpan = 2) {

    private val summaryView: TextView
    private val grantMicPill: TextView
    private val homeRolePill: TextView
    private val armKioskPill: TextView
    private val batteryPill: TextView
    private val adminPill: TextView

    init {
        eyebrowView.text = "SETUP READINESS"
        setBadgeText("Setup Mode", AmbientColors.STATE_WARNING)

        summaryView = TextView(context).apply {
            textSize = 14f
            setTextColor(AmbientColors.TEXT_SECONDARY)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(10), 0, dp(10))
        }
        bodyColumn.addView(summaryView)

        val row1 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        grantMicPill = makeChipButton("Grant Mic", onClick = onGrantMic)
        homeRolePill = makeChipButton("Home Role", onClick = onRequestHomeRole)
        row1.addView(grantMicPill, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        row1.addView(homeRolePill, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bodyColumn.addView(row1)

        val row2 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        armKioskPill = makeChipButton("Arm Kiosk", onClick = onArmKiosk)
        batteryPill = makeChipButton("Battery", onClick = onBatteryOpt)
        adminPill = makeChipButton("Admin", onClick = onOpenAdmin)
        row2.addView(armKioskPill, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f).apply { marginEnd = dp(6) })
        row2.addView(batteryPill, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        row2.addView(adminPill, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f))
        bodyColumn.addView(row2)
    }

    override fun bindSlotAndRuntime(slot: WidgetSlotConfig, runtime: OrbitWidgetRuntimeSnapshot) {
        super.bindSlotAndRuntime(slot, runtime)
        bind(runtime.setupFeed)
    }

    fun bind(feed: SetupReadinessFeed) {
        val statusText = when {
            !feed.hasMicPermission -> "Grant microphone access to enable the local voice service."
            feed.isMaintenancePaused -> "Kiosk is paused for maintenance. Arm to resume 24/7 mode."
            !feed.isKioskArmed -> "Tap Arm Kiosk to lock into dedicated hub mode. Hides automatically once armed."
            else -> "Ready."
        }
        summaryView.text = statusText
        setBadgeText(
            if (feed.isMaintenancePaused) "Paused" else "Setup Mode",
            if (feed.isMaintenancePaused) AmbientColors.STATE_WARNING else accentPreset.primaryArgb
        )

        grantMicPill.visibility = if (feed.hasMicPermission) View.GONE else View.VISIBLE
        homeRolePill.text = if (feed.isHomeRoleHeld) "Home ✓" else "Home Role"
        armKioskPill.text = if (feed.isKioskArmed && !feed.isMaintenancePaused) "Armed ✓" else "Arm Kiosk"
        armKioskPill.background = chipDrawable(
            if (!feed.isKioskArmed || feed.isMaintenancePaused) accentPreset.surfaceTintArgb else AmbientColors.SURFACE_CHIP,
            if (!feed.isKioskArmed || feed.isMaintenancePaused) ColorMath.withAlphaFraction(accentPreset.primaryArgb, 0.6f) else AmbientColors.BORDER_HAIRLINE_BASE,
            12f
        )
        batteryPill.text = if (feed.isBatteryOptimizationIgnored) "Battery ✓" else "Battery"
    }
}

/**
 * Clock & Date Hero card supporting per-instance label, 24h/12h, style, timezone, and wake footer.
 */
class ClockCardView(
    context: Context,
    slotId: String,
    columnSpan: Int
) : BaseOrbitCardView(context, slotId, columnSpan) {

    private val arcView = PrecisionArcBackdropView(context)
    private val digitsContainer = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
    }
    private val hourView: TextView
    private val colonView: TextView
    private val minuteView: TextView
    private val amPmView: TextView
    private val footerRow: LinearLayout
    private val footerLeftView: TextView
    private val footerRightView: TextView

    private var use24Hour: Boolean = true
    private var clockStyle: ClockVisualStyle = ClockVisualStyle.TYPOGRAPHIC
    private var warmAmberNight: Boolean = false
    private var timerSummary: String = "No active timers"
    private var wakePhrase: String = "Okay Nabu"
    private var timezoneId: String = "local"
    private var showWakeFooter: Boolean = true

    init {
        eyebrowView.text = "ASSISTANT"
        setBadgeText("WED • DEC 30")

        val heroFrame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        heroFrame.addView(arcView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val baseHeroSp = if (resources.displayMetrics.heightPixels / density <= 370f) 66f else 78f
        val heroSizeSp = when {
            columnSpan <= 2 -> baseHeroSp * 0.72f
            columnSpan >= 4 -> baseHeroSp * 1.06f
            else -> baseHeroSp
        }
        fun makeDigit(): TextView = TextView(context).apply {
            textSize = heroSizeSp
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            letterSpacing = -0.02f
            includeFontPadding = false
            setTextColor(AmbientColors.TEXT_HERO_IDLE)
        }
        hourView = makeDigit()
        colonView = makeDigit().apply { text = ":" }
        minuteView = makeDigit()
        amPmView = TextView(context).apply {
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(AmbientColors.TEXT_MUTED)
            setPadding(dp(5), dp(22), 0, 0)
            visibility = View.GONE
        }

        digitsContainer.addView(hourView)
        digitsContainer.addView(colonView)
        digitsContainer.addView(minuteView)
        digitsContainer.addView(amPmView)
        heroFrame.addView(
            digitsContainer,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
        bodyColumn.addView(heroFrame)

        footerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        footerLeftView = TextView(context).apply {
            textSize = 13f
            setTextColor(AmbientColors.TEXT_SECONDARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        footerRightView = TextView(context).apply {
            textSize = 11.5f
            setTextColor(AmbientColors.TEXT_MUTED)
            maxLines = 1
        }
        footerRow.addView(footerLeftView)
        footerRow.addView(footerRightView)
        bodyColumn.addView(footerRow)

        refreshClock()
    }

    override fun bindSlotAndRuntime(slot: WidgetSlotConfig, runtime: OrbitWidgetRuntimeSnapshot) {
        super.bindSlotAndRuntime(slot, runtime)
        val prefs = runtime.prefs
        val cfg = currentSlotConfig
        val overrideLabel = cfg.getString("label", "")
        eyebrowView.text = if (overrideLabel.isNotBlank()) overrideLabel.uppercase(Locale.US) else prefs.roomLabel.uppercase(Locale.US)
        use24Hour = cfg.getBoolean("use24h", prefs.use24HourClock)
        clockStyle = ClockVisualStyle.fromId(cfg.getString("clockStyle", prefs.clockStyle.id))
        timezoneId = cfg.getString("timezone", "local")
        showWakeFooter = cfg.getBoolean("showWakeFooter", true)
        warmAmberNight = prefs.warmAmberNightNumerals
        timerSummary = runtime.activeTimerSummary
        wakePhrase = prefs.activeWakePhrase
        refreshClock(runtime.nowMs)
    }

    override fun onMinuteTick(nowMs: Long) {
        refreshClock(nowMs)
    }

    fun refreshClock(nowMs: Long = System.currentTimeMillis()) {
        val tz = if (timezoneId == "local" || timezoneId.isBlank()) TimeZone.getDefault() else TimeZone.getTimeZone(timezoneId)
        val cal = Calendar.getInstance(tz).apply { timeInMillis = nowMs }
        val hour24 = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val dateFmt = SimpleDateFormat("EEE • MMM d", Locale.US).apply { timeZone = tz }
        val dayLabel = dateFmt.format(Date(nowMs)).uppercase(Locale.US)
        val badgeText = if (timezoneId == "local" || timezoneId.isBlank()) {
            dayLabel
        } else {
            "${timezoneId.substringAfterLast('/').replace('_', ' ').uppercase(Locale.US)} • $dayLabel"
        }
        setBadgeText(badgeText, AmbientColors.TEXT_SECONDARY)

        val displayHour = if (use24Hour) {
            String.format(Locale.US, "%02d", hour24)
        } else {
            val h12 = if (hour24 % 12 == 0) 12 else hour24 % 12
            String.format(Locale.US, "%d", h12)
        }
        hourView.text = displayHour
        minuteView.text = String.format(Locale.US, "%02d", minute)
        amPmView.visibility = if (use24Hour) View.GONE else View.VISIBLE
        amPmView.text = if (hour24 < 12) "AM" else "PM"

        val baseTextColor = when {
            nightDim && warmAmberNight -> AmbientColors.TEXT_HERO_NIGHT_AMBER
            nightDim -> AmbientColors.TEXT_HERO_NIGHT
            else -> AmbientColors.TEXT_HERO_IDLE
        }
        hourView.setTextColor(baseTextColor)
        colonView.setTextColor(ColorMath.withAlphaFraction(baseTextColor, 0.55f))
        minuteView.setTextColor(
            if (clockStyle == ClockVisualStyle.SPLIT_MINIMAL) {
                if (nightDim) ColorMath.withAlphaFraction(accentPreset.primaryArgb, 0.7f) else accentPreset.primaryArgb
            } else {
                baseTextColor
            }
        )

        arcView.visibility = if (clockStyle == ClockVisualStyle.PRECISION_ARC) View.VISIBLE else View.GONE
        arcView.updateProgress((hour24 * 60 + minute) / 1440f, accentPreset.primaryArgb)

        val isTimerRunning = timerSummary.startsWith("Timer")
        footerLeftView.text = if (timezoneId == "local" || timezoneId.isBlank()) "◷ $timerSummary" else "◷ ${tz.id}"
        footerLeftView.setTextColor(if (isTimerRunning && timezoneId == "local") accentPreset.primaryArgb else AmbientColors.TEXT_SECONDARY)
        footerRightView.visibility = if (showWakeFooter) View.VISIBLE else View.GONE
        footerRightView.text = "“$wakePhrase”"
    }

    override fun applyFocusVisual(
        accent: AccentPreset,
        focusFraction: Float,
        nightDim: Boolean,
        enableTier2Glow: Boolean
    ) {
        super.applyFocusVisual(accent, focusFraction, nightDim, enableTier2Glow)
        if (clockStyle == ClockVisualStyle.SPLIT_MINIMAL) {
            minuteView.setTextColor(
                if (nightDim) ColorMath.withAlphaFraction(accent.primaryArgb, 0.7f) else accent.primaryArgb
            )
        }
        arcView.updateProgress(arcView.progress, accent.primaryArgb)
    }

    private class PrecisionArcBackdropView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
            color = AmbientColors.DIVIDER_SUBTLE
        }
        private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * density
            strokeCap = Paint.Cap.ROUND
            color = ColorMath.withAlphaFraction(AccentPreset.DEFAULT.primaryArgb, 0.50f)
        }
        private val rect = RectF()
        var progress: Float = 0.5f
            private set

        fun updateProgress(p: Float, accentArgb: Int) {
            progress = p.coerceIn(0f, 1f)
            progressPaint.color = ColorMath.withAlphaFraction(accentArgb, 0.45f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val size = min(width, height).toFloat() * 0.92f
            if (size <= 0f) return
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = size * 0.5f
            rect.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(rect, -90f, 360f, false, trackPaint)
            canvas.drawArc(rect, -90f, 360f * progress, false, progressPaint)
        }
    }
}

/**
 * Weather & Forecast card with per-instance location, °C/°F unit, forecast toggle, and optional sample mode.
 */
class WeatherCardView(
    context: Context,
    slotId: String,
    columnSpan: Int
) : BaseOrbitCardView(context, slotId, columnSpan) {

    private val tempView: TextView
    private val conditionView: TextView
    private val hiLoView: TextView
    private val glyphView = WeatherGlyphView(context)
    private val divider: View
    private val forecastRow = LinearLayout(context)

    private var unit: String = "C"
    private var showForecast: Boolean = true

    init {
        eyebrowView.text = "WEATHER"
        setBadgeText("Local")

        val mainRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        tempView = TextView(context).apply {
            textSize = 48f
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            setTextColor(AmbientColors.TEXT_HERO_IDLE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val rightCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val glyphHolder = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(36)).apply { gravity = Gravity.END }
        }
        glyphHolder.addView(glyphView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        conditionView = TextView(context).apply {
            textSize = 14f
            gravity = Gravity.END
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(AmbientColors.TEXT_PRIMARY)
            setPadding(0, dp(4), 0, 0)
        }
        hiLoView = TextView(context).apply {
            textSize = 12f
            gravity = Gravity.END
            fontFeatureSettings = "tnum"
            setTextColor(AmbientColors.TEXT_SECONDARY)
            setPadding(0, dp(2), 0, 0)
        }
        rightCol.addView(glyphHolder)
        rightCol.addView(conditionView)
        rightCol.addView(hiLoView)

        mainRow.addView(tempView)
        mainRow.addView(rightCol)
        bodyColumn.addView(mainRow)

        divider = View(context).apply {
            setBackgroundColor(AmbientColors.DIVIDER_SUBTLE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                bottomMargin = dp(8)
            }
        }
        bodyColumn.addView(divider)

        forecastRow.apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        bodyColumn.addView(forecastRow)

        bind(WeatherFeed())
    }

    override fun bindSlotAndRuntime(slot: WidgetSlotConfig, runtime: OrbitWidgetRuntimeSnapshot) {
        super.bindSlotAndRuntime(slot, runtime)
        val cfg = currentSlotConfig
        val loc = cfg.getString("location", runtime.weatherFeed.location).ifBlank { "Local" }
        unit = cfg.getString("unit", "C").uppercase(Locale.US)
        showForecast = cfg.getBoolean("showForecast", true)
        val showPreview = cfg.getBoolean("showPreviewData", false)

        val feed = if (runtime.weatherFeed.currentTempCelsius != null) {
            runtime.weatherFeed.copy(location = loc)
        } else if (showPreview) {
            WeatherFeed(
                location = loc,
                currentTempCelsius = 22,
                conditionLabel = "Partly Cloudy",
                highCelsius = 24,
                lowCelsius = 13,
                iconKind = WeatherIconKind.PARTLY_CLOUDY,
                isDemoPreview = true,
                forecast = listOf(
                    ForecastInterval("18:00", 19, WeatherIconKind.CLOUDY),
                    ForecastInterval("21:00", 16, WeatherIconKind.NIGHT_CLEAR),
                    ForecastInterval("00:00", 14, WeatherIconKind.NIGHT_CLEAR)
                )
            )
        } else {
            runtime.weatherFeed.copy(location = loc)
        }
        bind(feed)
    }

    fun bind(feed: WeatherFeed) {
        divider.visibility = if (showForecast) View.VISIBLE else View.GONE
        forecastRow.visibility = if (showForecast) View.VISIBLE else View.GONE

        if (feed.currentTempCelsius == null) {
            setBadgeText("${feed.location} • Offline", AmbientColors.TEXT_MUTED)
            tempView.text = "--°"
            conditionView.text = feed.conditionLabel
            hiLoView.text = "Gateway connects in M4"
            glyphView.setState(WeatherIconKind.PARTLY_CLOUDY, AmbientColors.TEXT_MUTED)
            populateForecastColumns(
                listOf(
                    ForecastInterval("18:00", -999, WeatherIconKind.CLOUDY),
                    ForecastInterval("21:00", -999, WeatherIconKind.NIGHT_CLEAR),
                    ForecastInterval("00:00", -999, WeatherIconKind.NIGHT_CLEAR)
                ),
                placeholder = true
            )
            return
        }

        val badgeText = when {
            feed.isDemoPreview -> "${feed.location} • Sample"
            feed.isCached -> "Cached • ${feed.cacheAgeMinutes}m"
            else -> feed.location
        }
        val badgeColor = if (feed.isCached) AmbientColors.STATE_WARNING else AmbientColors.TEXT_SECONDARY
        setBadgeText(badgeText, badgeColor)
        tempView.text = "${convertTemp(feed.currentTempCelsius)}°"
        conditionView.text = feed.conditionLabel
        hiLoView.text = if (feed.highCelsius != null && feed.lowCelsius != null) {
            "H: ${convertTemp(feed.highCelsius)}°  L: ${convertTemp(feed.lowCelsius)}°"
        } else ""
        glyphView.setState(feed.iconKind, accentPreset.primaryArgb)
        populateForecastColumns(feed.forecast.take(3), placeholder = false)
    }

    private fun convertTemp(celsius: Int): Int =
        if (unit == "F") (celsius * 9f / 5f + 32f).roundToInt() else celsius

    private fun populateForecastColumns(items: List<ForecastInterval>, placeholder: Boolean) {
        forecastRow.removeAllViews()
        items.forEachIndexed { idx, interval ->
            if (idx > 0) {
                forecastRow.addView(
                    View(context).apply {
                        setBackgroundColor(AmbientColors.DIVIDER_SUBTLE)
                        layoutParams = LinearLayout.LayoutParams(1, dp(24)).apply { gravity = Gravity.CENTER_VERTICAL }
                    }
                )
            }
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(context).apply {
                text = interval.timeLabel
                textSize = 11f
                fontFeatureSettings = "tnum"
                setTextColor(AmbientColors.TEXT_MUTED)
            })
            col.addView(TextView(context).apply {
                text = if (placeholder) "--°" else "${convertTemp(interval.tempCelsius)}°"
                textSize = 13.5f
                fontFeatureSettings = "tnum"
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (placeholder) AmbientColors.TEXT_MUTED else AmbientColors.TEXT_PRIMARY)
            })
            forecastRow.addView(col)
        }
    }

    private class WeatherGlyphView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.75f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = AccentPreset.DEFAULT.primaryArgb
        }
        private val cloudPath = Path()
        private var kind: WeatherIconKind = WeatherIconKind.PARTLY_CLOUDY

        fun setState(kind: WeatherIconKind, colorArgb: Int) {
            this.kind = kind
            strokePaint.color = colorArgb
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            when (kind) {
                WeatherIconKind.SUN -> canvas.drawCircle(w * 0.55f, h * 0.5f, min(w, h) * 0.28f, strokePaint)
                WeatherIconKind.NIGHT_CLEAR -> canvas.drawArc(w * 0.25f, h * 0.18f, w * 0.85f, h * 0.82f, 40f, 240f, false, strokePaint)
                else -> {
                    if (kind == WeatherIconKind.PARTLY_CLOUDY) {
                        canvas.drawCircle(w * 0.34f, h * 0.34f, min(w, h) * 0.18f, strokePaint)
                    }
                    cloudPath.reset()
                    cloudPath.moveTo(w * 0.28f, h * 0.72f)
                    cloudPath.lineTo(w * 0.76f, h * 0.72f)
                    cloudPath.quadTo(w * 0.90f, h * 0.72f, w * 0.88f, h * 0.54f)
                    cloudPath.quadTo(w * 0.86f, h * 0.36f, w * 0.66f, h * 0.38f)
                    cloudPath.quadTo(w * 0.56f, h * 0.20f, w * 0.38f, h * 0.36f)
                    cloudPath.quadTo(w * 0.20f, h * 0.38f, w * 0.20f, h * 0.56f)
                    cloudPath.quadTo(w * 0.20f, h * 0.72f, w * 0.28f, h * 0.72f)
                    canvas.drawPath(cloudPath, strokePaint)
                    if (kind == WeatherIconKind.RAIN) {
                        canvas.drawLine(w * 0.38f, h * 0.79f, w * 0.33f, h * 0.92f, strokePaint)
                        canvas.drawLine(w * 0.56f, h * 0.79f, w * 0.51f, h * 0.92f, strokePaint)
                        canvas.drawLine(w * 0.72f, h * 0.79f, w * 0.67f, h * 0.92f, strokePaint)
                    }
                }
            }
        }
    }
}

/**
 * Last Assistant Answer card with configurable text scale & prompt quote visibility.
 */
class LastAnswerCardView(
    context: Context,
    slotId: String,
    columnSpan: Int
) : BaseOrbitCardView(context, slotId, columnSpan) {

    private val promptView: TextView
    private val answerView: TextView
    private var currentFeed: LastAnswerFeed = LastAnswerFeed()
    private var showPromptQuote: Boolean = true
    private var wakePhrase: String = "Okay Nabu"

    init {
        eyebrowView.text = "LAST ANSWER"
        setBadgeText("Ready")

        promptView = TextView(context).apply {
            textSize = 13.5f
            setTextColor(AmbientColors.TEXT_SECONDARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(12), 0, dp(6))
        }
        answerView = TextView(context).apply {
            textSize = 19.5f
            setLineSpacing(dpF(3f), 1f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(AmbientColors.TEXT_PRIMARY)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        bodyColumn.addView(promptView)
        bodyColumn.addView(answerView)
        bind(currentFeed, wakePhrase)
    }

    override fun bindSlotAndRuntime(slot: WidgetSlotConfig, runtime: OrbitWidgetRuntimeSnapshot) {
        super.bindSlotAndRuntime(slot, runtime)
        val cfg = currentSlotConfig
        showPromptQuote = cfg.getBoolean("showPromptQuote", true)
        wakePhrase = runtime.prefs.activeWakePhrase
        answerView.textSize = when (cfg.getString("textScale", "standard")) {
            "compact" -> 16f
            "large" -> 23f
            else -> 19.5f
        }
        bind(runtime.lastAnswerFeed, wakePhrase, runtime.nowMs)
    }

    override fun onMinuteTick(nowMs: Long) {
        bind(currentFeed, wakePhrase, nowMs)
    }

    fun bind(feed: LastAnswerFeed, wakePhrase: String, nowMs: Long = System.currentTimeMillis()) {
        currentFeed = feed
        this.wakePhrase = wakePhrase
        if (feed.answerText.isNullOrBlank()) {
            setBadgeText("Standalone")
            promptView.visibility = View.GONE
            answerView.setTextColor(AmbientColors.TEXT_SECONDARY)
            answerView.text = "Say “$wakePhrase” or tap Simulate to test a turn."
            return
        }
        val ageText = if (feed.timestampMs > 0L) {
            val secs = ((nowMs - feed.timestampMs) / 1000L).coerceAtLeast(0L)
            when {
                secs < 60L -> "just now"
                secs < 3600L -> "${secs / 60L}m ago"
                else -> "${secs / 3600L}h ago"
            }
        } else {
            "latest"
        }
        setBadgeText("${feed.sourceLabel} • $ageText", accentPreset.primaryArgb)
        promptView.visibility = if (showPromptQuote && !feed.promptText.isNullOrBlank()) View.VISIBLE else View.GONE
        promptView.text = "“${feed.promptText}”"
        answerView.setTextColor(AmbientColors.TEXT_PRIMARY)
        answerView.text = feed.answerText
    }
}

/**
 * Multi-instance pinned text/note card for room notes, focus hours, or Wi-Fi info.
 */
class PinboardNoteCardView(
    context: Context,
    slotId: String,
    columnSpan: Int
) : BaseOrbitCardView(context, slotId, columnSpan) {

    private val noteBodyView: TextView = TextView(context).apply {
        textSize = 18.5f
        setLineSpacing(dpF(4f), 1f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(AmbientColors.TEXT_PRIMARY)
        maxLines = 5
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, dp(14), 0, 0)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
    }

    init {
        eyebrowView.text = "PINBOARD"
        setBadgeText("Pinned")
        bodyColumn.addView(noteBodyView)
    }

    override fun bindSlotAndRuntime(slot: WidgetSlotConfig, runtime: OrbitWidgetRuntimeSnapshot) {
        super.bindSlotAndRuntime(slot, runtime)
        val cfg = currentSlotConfig
        val pushed = runtime.pinboardOverrides[slot.slotId] ?: runtime.pinboardOverrides["*"]
        eyebrowView.text = (pushed?.title ?: cfg.getString("title", "PINBOARD")).uppercase(Locale.US)
        val badge = pushed?.badge ?: cfg.getString("badge", "Pinned")
        val highlight = pushed?.accentBorder ?: cfg.getBoolean("accentBorder", false)
        setBadgeText(badge, if (highlight) accentPreset.primaryArgb else AmbientColors.TEXT_SECONDARY)
        noteBodyView.text = pushed?.body ?: cfg.getString("body", "Edit this note in Customize > Deck.")
        alertBorderArgb = if (highlight) accentPreset.primaryArgb else null
        cardDrawable.updateStyle(
            accentPreset.primaryArgb,
            accentPreset.glowArgb,
            focusFraction,
            nightDim,
            enableTier2Glow,
            alertBorderArgb
        )
    }
}

/**
 * Timers & Agenda card with configurable preset profile and visible agenda row count.
 */
class TimersAgendaCardView(
    context: Context,
    slotId: String,
    columnSpan: Int,
    private val onTimerSummaryChanged: (String) -> Unit,
    private val onSoundCue: (OrbitSoundCue) -> Unit = {}
) : BaseOrbitCardView(context, slotId, columnSpan) {

    private val handler = Handler(Looper.getMainLooper())
    private var remainingSec: Int = 0
    private var totalSec: Int = 0
    private var isTimerRunning: Boolean = false
    private var isTimerPaused: Boolean = false
    private var lastProfile: String = ""
    private var agendaRows: Int = 2

    private val presetRow = LinearLayout(context)
    private val activeTimerRow = LinearLayout(context)
    private val countdownView: TextView
    private val progressTrack = View(context)
    private val progressFill = View(context)
    private val pauseButton: TextView
    private val agendaDivider: View
    private val agendaContainer = LinearLayout(context)

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isTimerRunning || isTimerPaused) return
            remainingSec = (remainingSec - 1).coerceAtLeast(0)
            renderTimerZone()
            if (remainingSec > 0) {
                handler.postDelayed(this, 1_000L)
            } else {
                isTimerRunning = false
                isTimerPaused = false
                onTimerSummaryChanged("Timer complete")
                onSoundCue(OrbitSoundCue.TIMER_COMPLETE)
                renderTimerZone()
            }
        }
    }

    init {
        eyebrowView.text = "TIMERS & AGENDA"
        setBadgeText("Idle • 0 Hz")

        presetRow.apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }
        bodyColumn.addView(presetRow)

        countdownView = TextView(context).apply {
            textSize = 32f
            fontFeatureSettings = "tnum"
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            setTextColor(AmbientColors.TEXT_HERO_IDLE)
        }
        pauseButton = makeChipButton("Pause", heightDp = 32) { togglePause() }
        val plusButton = makeChipButton("+1m", heightDp = 32) {
            remainingSec += 60
            totalSec += 60
            onSoundCue(OrbitSoundCue.TAP_SOFT)
            renderTimerZone()
        }
        val cancelButton = makeChipButton("✕", heightDp = 32) { stopTimer() }

        activeTimerRow.apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
            val top = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(countdownView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(plusButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })
                addView(pauseButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })
                addView(cancelButton)
            }
            val trackFrame = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply { topMargin = dp(6) }
            }
            progressTrack.setBackgroundColor(AmbientColors.DIVIDER_SUBTLE)
            progressFill.setBackgroundColor(accentPreset.primaryArgb)
            trackFrame.addView(progressTrack, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            trackFrame.addView(progressFill, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(top)
            addView(trackFrame)
        }
        bodyColumn.addView(activeTimerRow)

        agendaDivider = View(context).apply {
            setBackgroundColor(AmbientColors.DIVIDER_SUBTLE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                topMargin = dp(12)
                bottomMargin = dp(10)
            }
        }
        bodyColumn.addView(agendaDivider)

        agendaContainer.apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        bodyColumn.addView(agendaContainer)

        populatePresets("focus")
        bindAgenda(defaultAgenda())
    }

    override fun bindSlotAndRuntime(slot: WidgetSlotConfig, runtime: OrbitWidgetRuntimeSnapshot) {
        super.bindSlotAndRuntime(slot, runtime)
        val profile = currentSlotConfig.getString("presetProfile", "focus")
        if (profile != lastProfile) {
            populatePresets(profile)
        }
        agendaRows = currentSlotConfig.getInt("agendaRows", 2).coerceIn(0, 2)
        val items = if (runtime.hasLiveAgendaFeed) runtime.agendaFeed else defaultAgenda()
        if (runtime.hasLiveAgendaFeed && !isTimerRunning) {
            setBadgeText("Gateway • Live", accentPreset.primaryArgb)
        }
        bindAgenda(items)
    }

    private fun defaultAgenda(): List<AgendaItemFeed> = listOf(
        AgendaItemFeed("16:00", "Architecture Review", "in 24m"),
        AgendaItemFeed("18:30", "Evening Routine", "local")
    )

    private fun populatePresets(profile: String) {
        lastProfile = profile
        presetRow.removeAllViews()
        val presets = when (profile) {
            "quick" -> listOf(1 to "1m", 3 to "3m", 5 to "5m")
            "long" -> listOf(15 to "15m", 30 to "30m", 60 to "60m")
            else -> listOf(5 to "5m", 10 to "10m", 25 to "25m")
        }
        presets.forEachIndexed { idx, (mins, label) ->
            presetRow.addView(
                makeChipButton(label) { startTimer(mins * 60) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < presets.lastIndex) marginEnd = dp(6)
                }
            )
        }
    }

    fun bindAgenda(items: List<AgendaItemFeed>) {
        agendaDivider.visibility = if (agendaRows > 0) View.VISIBLE else View.GONE
        agendaContainer.visibility = if (agendaRows > 0) View.VISIBLE else View.GONE
        agendaContainer.removeAllViews()
        items.take(agendaRows).forEach { item ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            row.addView(View(context).apply {
                setBackgroundColor(accentPreset.primaryArgb)
                layoutParams = LinearLayout.LayoutParams(dp(2), dp(26)).apply { marginEnd = dp(10) }
            })
            row.addView(TextView(context).apply {
                text = item.timeLabel
                textSize = 12.5f
                fontFeatureSettings = "tnum"
                setTextColor(AmbientColors.TEXT_SECONDARY)
                layoutParams = LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            row.addView(TextView(context).apply {
                text = item.title
                textSize = 13.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(AmbientColors.TEXT_PRIMARY)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(TextView(context).apply {
                text = item.relativeLabel
                textSize = 11.5f
                setTextColor(AmbientColors.TEXT_MUTED)
            })
            agendaContainer.addView(row)
        }
    }

    fun startTimer(durationSec: Int) {
        handler.removeCallbacks(tickRunnable)
        totalSec = durationSec.coerceAtLeast(1)
        remainingSec = totalSec
        isTimerRunning = true
        isTimerPaused = false
        onSoundCue(OrbitSoundCue.TOGGLE_ON)
        renderTimerZone()
        handler.postDelayed(tickRunnable, 1_000L)
    }

    private fun togglePause() {
        isTimerPaused = !isTimerPaused
        onSoundCue(if (isTimerPaused) OrbitSoundCue.TOGGLE_OFF else OrbitSoundCue.TOGGLE_ON)
        if (!isTimerPaused && isTimerRunning) {
            handler.removeCallbacks(tickRunnable)
            handler.postDelayed(tickRunnable, 1_000L)
        } else {
            handler.removeCallbacks(tickRunnable)
        }
        renderTimerZone()
    }

    fun stopTimerFromExternal() {
        if (isTimerRunning) stopTimer()
    }

    private fun stopTimer() {
        handler.removeCallbacks(tickRunnable)
        isTimerRunning = false
        isTimerPaused = false
        remainingSec = 0
        onSoundCue(OrbitSoundCue.TOGGLE_OFF)
        renderTimerZone()
        onTimerSummaryChanged("No active timers")
    }

    private fun renderTimerZone() {
        if (!isTimerRunning) {
            presetRow.visibility = View.VISIBLE
            activeTimerRow.visibility = View.GONE
            setBadgeText("Idle • 0 Hz", AmbientColors.TEXT_SECONDARY)
            return
        }
        presetRow.visibility = View.GONE
        activeTimerRow.visibility = View.VISIBLE
        val m = remainingSec / 60
        val s = remainingSec % 60
        val formatted = String.format(Locale.US, "%02d:%02d", m, s)
        countdownView.text = formatted
        pauseButton.text = if (isTimerPaused) "Play" else "Pause"
        setBadgeText(if (isTimerPaused) "Paused" else "1 Active", accentPreset.primaryArgb)
        progressFill.setBackgroundColor(accentPreset.primaryArgb)
        val frac = (remainingSec.toFloat() / totalSec.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
        progressTrack.post {
            val lp = progressFill.layoutParams
            lp.width = (progressTrack.width * frac).toInt()
            progressFill.layoutParams = lp
        }
        onTimerSummaryChanged(if (isTimerPaused) "Timer paused • $formatted" else "Timer • $formatted remaining")
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(tickRunnable)
        super.onDetachedFromWindow()
    }
}

/**
 * Appliance Health card with configurable telemetry tile subset, °C/°F unit, and warn threshold.
 */
class ApplianceHealthCardView(
    context: Context,
    slotId: String,
    columnSpan: Int
) : BaseOrbitCardView(context, slotId, columnSpan) {

    private val gridContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        }
    }
    private val alertBanner = TextView(context).apply {
        textSize = 11.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(AmbientColors.STATE_CRITICAL)
        setPadding(0, dp(10), 0, 0)
        visibility = View.GONE
    }

    private var tempUnit: String = "C"
    private var warnTempC: Int = 40
    private var visibleMetrics: Set<String> = AmbientWidgetBlueprint.DEFAULT_HEALTH_METRICS

    init {
        eyebrowView.text = "APPLIANCE HEALTH"
        setBadgeText("NOMINAL", AmbientColors.STATE_SPEAKING)
        bodyColumn.addView(gridContainer)
        bodyColumn.addView(alertBanner)
        bind(ApplianceHealthFeed())
    }

    override fun bindSlotAndRuntime(slot: WidgetSlotConfig, runtime: OrbitWidgetRuntimeSnapshot) {
        super.bindSlotAndRuntime(slot, runtime)
        val cfg = currentSlotConfig
        tempUnit = cfg.getString("tempUnit", "C").uppercase(Locale.US)
        warnTempC = cfg.getInt("warnTempC", 40).coerceIn(36, 44)
        visibleMetrics = cfg.getStringSet("metrics", AmbientWidgetBlueprint.DEFAULT_HEALTH_METRICS)
            .ifEmpty { AmbientWidgetBlueprint.DEFAULT_HEALTH_METRICS }
        bind(runtime.healthFeed)
    }

    fun bind(feed: ApplianceHealthFeed) {
        val badgeColor = when (feed.thermalSeverityLabel) {
            "CRITICAL", "SEVERE" -> AmbientColors.STATE_CRITICAL
            "MODERATE" -> AmbientColors.STATE_WARNING
            else -> AmbientColors.STATE_SPEAKING
        }
        setBadgeText(feed.thermalSeverityLabel, badgeColor)

        val entries = mutableListOf<Triple<String, String, Int>>()
        if ("power" in visibleMetrics) {
            entries.add(
                Triple(
                    "POWER",
                    if (feed.isPluggedIn) "${feed.powerSourceLabel} • ${feed.batteryPercent}%" else "UNPLUGGED ${feed.batteryPercent}%",
                    if (feed.isPluggedIn) AmbientColors.TEXT_PRIMARY else AmbientColors.STATE_CRITICAL
                )
            )
        }
        if ("temp" in visibleMetrics) {
            val formattedTemp = if (tempUnit == "F") {
                String.format(Locale.US, "%.1f°F", feed.batteryTempCelsius * 9f / 5f + 32f)
            } else {
                String.format(Locale.US, "%.1f°C", feed.batteryTempCelsius)
            }
            val color = when {
                feed.batteryTempCelsius >= 45f -> AmbientColors.STATE_CRITICAL
                feed.batteryTempCelsius >= warnTempC.toFloat() -> AmbientColors.STATE_WARNING
                else -> AmbientColors.TEXT_PRIMARY
            }
            entries.add(Triple("BATTERY TEMP", formattedTemp, color))
        }
        if ("tier" in visibleMetrics) {
            val text = if (feed.isThermallyThrottled) {
                "T${feed.baseTier.ordinal} → T${feed.effectiveTier.ordinal}"
            } else {
                val fps = when (feed.effectiveTier) {
                    PerformanceTier.TIER_0_ULTRA_LIGHT -> "15 fps"
                    PerformanceTier.TIER_1_BALANCED -> "30 fps"
                    PerformanceTier.TIER_2_HIGH_CRAFT -> "60 fps"
                }
                "Tier ${feed.effectiveTier.ordinal} ($fps)"
            }
            entries.add(Triple("VISUAL TIER", text, if (feed.isThermallyThrottled) AmbientColors.STATE_WARNING else AmbientColors.TEXT_PRIMARY))
        }
        if ("link" in visibleMetrics) {
            val text = when {
                feed.voiceRuntimeSummary.isNotBlank() -> feed.voiceRuntimeSummary
                feed.voiceFgsStatus == "RUNNING_FOREGROUND" -> "FGS Live • ${feed.linkStatus}"
                else -> "${feed.voiceFgsStatus} • ${feed.linkStatus}"
            }
            entries.add(Triple("VOICE & LINK", text, AmbientColors.TEXT_PRIMARY))
        }

        gridContainer.removeAllViews()
        var idx = 0
        while (idx < entries.size) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = dp(8)
                }
            }
            val left = entries[idx]
            row.addView(makeMetricTile(left.first, left.second, left.third), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx + 1 < entries.size) marginEnd = dp(8)
            })
            if (idx + 1 < entries.size) {
                val right = entries[idx + 1]
                row.addView(makeMetricTile(right.first, right.second, right.third), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            gridContainer.addView(row)
            idx += 2
        }

        val notices = listOf(feed.activeAlerts.joinToString(", "), feed.unencryptedWarning).filter { it.isNotEmpty() }
        alertBanner.maxLines = notices.size.coerceAtLeast(1)
        alertBanner.setTextColor(
            if (feed.activeAlerts.isEmpty()) AmbientColors.STATE_WARNING else AmbientColors.STATE_CRITICAL
        )
        alertBanner.text = notices.joinToString("\n") { "⚠ $it" }
        alertBanner.visibility = if (notices.isEmpty()) View.GONE else View.VISIBLE
        if (feed.activeAlerts.isNotEmpty()) {
            alertBorderArgb = if (feed.hasCriticalAlert) AmbientColors.STATE_CRITICAL else AmbientColors.STATE_WARNING
        } else {
            alertBorderArgb = null
        }
        cardDrawable.updateStyle(accentPreset.primaryArgb, accentPreset.glowArgb, focusFraction, nightDim, enableTier2Glow, alertBorderArgb)
    }

    private fun makeMetricTile(label: String, valText: String, valColor: Int): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = chipDrawable(AmbientColors.SURFACE_CHIP, AmbientColors.BORDER_HAIRLINE_BASE, 12f)
            addView(TextView(context).apply {
                text = label
                textSize = 10.5f
                letterSpacing = 0.06f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(AmbientColors.TEXT_MUTED)
            })
            addView(TextView(context).apply {
                text = valText
                textSize = 15f
                fontFeatureSettings = "tnum"
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(valColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            })
        }
}

/**
 * Modular Quick Controls card dynamically rendering the user-selected action tiles.
 */
class QuickControlsCardView(
    context: Context,
    slotId: String,
    columnSpan: Int,
    private val onToggleMicMute: () -> Unit,
    private val onToggleNightDim: () -> Unit,
    private val onToggleSoundEffects: () -> Unit,
    private val onCycleTier: () -> Unit,
    private val onSimulateWake: () -> Unit,
    private val onSwapWakePhrase: () -> Unit,
    private val onStepDriftNow: () -> Unit,
    private val onOpenCustomize: () -> Unit,
    private val onSoundCue: (OrbitSoundCue) -> Unit = {}
) : BaseOrbitCardView(context, slotId, columnSpan) {

    private val gridContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        }
    }

    init {
        eyebrowView.text = "QUICK CONTROLS"
        setBadgeText("Hub")
        bodyColumn.addView(gridContainer)
        bodyColumn.addView(
            makeChipButton("⚙ Customize Widgets & Modules", heightDp = 36, onClick = onOpenCustomize).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(10)
                }
            }
        )
    }

    override fun bindSlotAndRuntime(slot: WidgetSlotConfig, runtime: OrbitWidgetRuntimeSnapshot) {
        super.bindSlotAndRuntime(slot, runtime)
        val selected = currentSlotConfig.getStringSet("tiles", AmbientWidgetBlueprint.DEFAULT_QUICK_CONTROL_TILES)
            .ifEmpty { AmbientWidgetBlueprint.DEFAULT_QUICK_CONTROL_TILES }
        renderTiles(runtime.prefs, runtime.isNightDimActive, selected)
    }

    private fun renderTiles(prefs: AmbientUiPreferences, isNightDimActive: Boolean, selected: Set<String>) {
        val orderedIds = listOf("mic_mute", "night_dim", "sound_fx", "tier_cycle", "simulate", "wake_swap", "step_drift")
            .filter { it in selected }
        val cols = if (orderedIds.size > 4) 3 else 2
        val tileHeight = if (orderedIds.size > 4) 44 else 50

        gridContainer.removeAllViews()
        var idx = 0
        while (idx < orderedIds.size) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = dp(8)
                }
            }
            for (c in 0 until cols) {
                if (idx + c >= orderedIds.size) break
                val id = orderedIds[idx + c]
                val btn = buildTile(id, prefs, isNightDimActive, tileHeight)
                row.addView(btn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (c < cols - 1 && idx + c + 1 < orderedIds.size) marginEnd = dp(6)
                })
            }
            gridContainer.addView(row)
            idx += cols
        }
    }

    private fun buildTile(id: String, prefs: AmbientUiPreferences, isNightDimActive: Boolean, heightDp: Int): TextView =
        when (id) {
            "mic_mute" -> if (prefs.isMicMuted) {
                makeChipButton("Mic Muted", 0x26F87171, AmbientColors.STATE_CRITICAL, AmbientColors.STATE_CRITICAL, heightDp) {
                    onToggleMicMute()
                    onSoundCue(OrbitSoundCue.TOGGLE_ON)
                }
            } else {
                makeChipButton("Mic Live", heightDp = heightDp) {
                    onToggleMicMute()
                    onSoundCue(OrbitSoundCue.TOGGLE_OFF)
                }
            }
            "night_dim" -> makeChipButton(
                if (isNightDimActive) "Night Dim: ON" else "Normal Bright",
                bgColor = if (isNightDimActive) prefs.accentPreset.surfaceTintArgb else AmbientColors.SURFACE_CHIP,
                borderColor = if (isNightDimActive) ColorMath.withAlphaFraction(prefs.accentPreset.primaryArgb, 0.55f) else AmbientColors.BORDER_HAIRLINE_BASE,
                heightDp = heightDp
            ) {
                onToggleNightDim()
                onSoundCue(if (isNightDimActive) OrbitSoundCue.TOGGLE_OFF else OrbitSoundCue.TOGGLE_ON)
            }
            "sound_fx" -> makeChipButton(
                if (prefs.soundEffectsEnabled) "Sound: ON" else "Sound: OFF",
                bgColor = if (prefs.soundEffectsEnabled) prefs.accentPreset.surfaceTintArgb else AmbientColors.SURFACE_CHIP,
                borderColor = if (prefs.soundEffectsEnabled) ColorMath.withAlphaFraction(prefs.accentPreset.primaryArgb, 0.55f) else AmbientColors.BORDER_HAIRLINE_BASE,
                heightDp = heightDp
            ) {
                val turningOn = !prefs.soundEffectsEnabled
                onToggleSoundEffects()
                if (turningOn) onSoundCue(OrbitSoundCue.TOGGLE_ON)
            }
            "tier_cycle" -> {
                val tierText = when (prefs.preferredTier) {
                    PerformanceTier.TIER_0_ULTRA_LIGHT -> "Tier 0 • 15fps"
                    PerformanceTier.TIER_1_BALANCED -> "Tier 1 • 30fps"
                    PerformanceTier.TIER_2_HIGH_CRAFT -> "Tier 2 • 60fps"
                }
                makeChipButton(tierText, heightDp = heightDp) {
                    onCycleTier()
                    onSoundCue(OrbitSoundCue.TAP_SOFT)
                }
            }
            "simulate" -> makeChipButton(
                "◈ Simulate",
                bgColor = prefs.accentPreset.surfaceTintArgb,
                borderColor = ColorMath.withAlphaFraction(prefs.accentPreset.primaryArgb, 0.5f),
                heightDp = heightDp,
                onClick = onSimulateWake
            )
            "wake_swap" -> makeChipButton(
                "“${prefs.activeWakePhrase}”",
                heightDp = heightDp
            ) {
                onSwapWakePhrase()
                onSoundCue(OrbitSoundCue.TAP_SOFT)
            }
            else -> makeChipButton(
                "Step Drift",
                heightDp = heightDp
            ) {
                onStepDriftNow()
                onSoundCue(OrbitSoundCue.TAP_SOFT)
            }
        }
}

/**
 * Optional multi-instance Smart Home entity tiles card backed by Home Assistant WebSocket (`M5`).
 * Remains disabled by default until Home Assistant is enabled and paired.
 */
class SmartHomeTilesCardView(
    context: Context,
    slotId: String,
    columnSpan: Int,
    private val onSoundCue: (OrbitSoundCue) -> Unit = {},
    private val onEntityTapped: (entityId: String, currentIsOn: Boolean) -> Unit = { _, _ -> }
) : BaseOrbitCardView(context, slotId, columnSpan) {

    private val allCatalog = linkedMapOf(
        "desk_lamp" to SmartHomeTileFeed("light.desk", "Desk Lamp", "OFF", false),
        "ceiling" to SmartHomeTileFeed("light.room", "Ceiling", "OFF", false),
        "fan" to SmartHomeTileFeed("switch.fan", "Fan", "OFF", false),
        "night_scene" to SmartHomeTileFeed("scene.night", "Night Scene", "Ready", false),
        "purifier" to SmartHomeTileFeed("fan.purifier", "Purifier", "OFF", false),
        "blinds" to SmartHomeTileFeed("cover.blinds", "Blinds", "Open", false)
    )
    private val localStates = LinkedHashMap<String, SmartHomeTileFeed>()
    private var liveHaEntities: Map<String, HaEntityTileState> = emptyMap()
    private var haLinkState: HaIntegrationLinkState = HaIntegrationLinkState.DISABLED
    private var resolvedTiles: List<SmartHomeTileFeed> = emptyList()
    private val grid = LinearLayout(context)

    init {
        eyebrowView.text = "SMART HOME"
        setBadgeText("HA Disabled", AmbientColors.TEXT_MUTED)
        grid.apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }
        bodyColumn.addView(grid)
        resolvedTiles = allCatalog.values.take(4)
        renderTiles()
    }

    override fun bindSlotAndRuntime(slot: WidgetSlotConfig, runtime: OrbitWidgetRuntimeSnapshot) {
        super.bindSlotAndRuntime(slot, runtime)
        val room = currentSlotConfig.getString("room", "Room")
        eyebrowView.text = room.uppercase(Locale.US)
        haLinkState = runtime.haLinkState
        liveHaEntities = runtime.haEntities

        when (haLinkState) {
            HaIntegrationLinkState.CONNECTED -> setBadgeText(
                "HA Live",
                accentPreset.primaryArgb,
                accentPreset.surfaceTintArgb,
                ColorMath.withAlphaFraction(accentPreset.primaryArgb, 0.55f)
            )
            HaIntegrationLinkState.AUTH_ERROR -> setBadgeText("HA Auth Error", AmbientColors.STATE_CRITICAL)
            HaIntegrationLinkState.OFFLINE_DEGRADED -> setBadgeText("HA Offline", AmbientColors.STATE_WARNING)
            HaIntegrationLinkState.CONNECTING -> setBadgeText("HA Connecting…", AmbientColors.TEXT_SECONDARY)
            HaIntegrationLinkState.READY_UNCONFIGURED -> setBadgeText("HA Unset", AmbientColors.TEXT_MUTED)
            HaIntegrationLinkState.DISABLED -> setBadgeText("HA Disabled", AmbientColors.TEXT_MUTED)
        }

        val customCsv = currentSlotConfig.getString("customEntities", "")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        resolvedTiles = if (customCsv.isNotEmpty()) {
            customCsv.take(6).map { entityId ->
                val fallbackName = entityId.substringAfter('.').replace('_', ' ').replaceFirstChar { it.uppercase(Locale.US) }
                resolveTile(SmartHomeTileFeed(entityId, fallbackName, "—", false))
            }
        } else {
            val entities = currentSlotConfig.getStringSet("entities", AmbientWidgetBlueprint.DEFAULT_SMART_HOME_ENTITIES)
                .ifEmpty { AmbientWidgetBlueprint.DEFAULT_SMART_HOME_ENTITIES }
            allCatalog.entries
                .filter { it.key in entities }
                .map { resolveTile(it.value) }
        }
        renderTiles()
    }

    private fun resolveTile(fallback: SmartHomeTileFeed): SmartHomeTileFeed {
        val live = liveHaEntities[fallback.entityId]
        return if (live != null) {
            SmartHomeTileFeed(live.entityId, live.friendlyName, live.stateLabel, live.isOn)
        } else {
            localStates[fallback.entityId] ?: fallback
        }
    }

    private fun renderTiles() {
        grid.removeAllViews()
        val cols = if (resolvedTiles.size > 4) 3 else 2
        val tileHeight = if (resolvedTiles.size > 4) 44 else 50
        var idx = 0
        while (idx < resolvedTiles.size) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = dp(8)
                }
            }
            for (c in 0 until cols) {
                if (idx + c >= resolvedTiles.size) break
                val item = resolvedTiles[idx + c]
                val btn = makeChipButton(
                    "${item.label} • ${item.stateLabel}",
                    bgColor = if (item.isOn) accentPreset.surfaceTintArgb else AmbientColors.SURFACE_CHIP,
                    borderColor = if (item.isOn) accentPreset.primaryArgb else AmbientColors.BORDER_HAIRLINE_BASE,
                    heightDp = tileHeight
                ) {
                    val toggled = !item.isOn
                    localStates[item.entityId] = item.copy(
                        isOn = toggled,
                        stateLabel = if (item.entityId.startsWith("scene.")) "Triggered" else if (toggled) "ON" else "OFF"
                    )
                    resolvedTiles = resolvedTiles.map {
                        if (it.entityId == item.entityId) localStates.getValue(item.entityId) else it
                    }
                    onSoundCue(if (toggled) OrbitSoundCue.TOGGLE_ON else OrbitSoundCue.TOGGLE_OFF)
                    renderTiles()
                    onEntityTapped(item.entityId, item.isOn)
                }
                row.addView(btn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (c < cols - 1 && idx + c + 1 < resolvedTiles.size) marginEnd = dp(6)
                })
            }
            grid.addView(row)
            idx += cols
        }
    }
}
