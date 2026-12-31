package ai.openbot.satellite.feature.ambient

/**
 * OLED-first visual design tokens for OpenBot Orbit (Milestone 2).
 *
 * Uses pure ARGB integer constants so unit tests run on the host JVM without
 * Android framework mocks.
 */
object AmbientColors {
    val CANVAS_TRUE_BLACK: Int = 0xFF000000.toInt()
    val CANVAS_LCD_FLOOR: Int = 0xFF05070C.toInt()

    val CARD_UNFOCUSED: Int = 0xEB0A0D13.toInt()
    val CARD_FOCUSED_TOP: Int = 0xFF121722.toInt()
    val CARD_FOCUSED_BOTTOM: Int = 0xFF0B0E15.toInt()
    val SURFACE_CHIP: Int = 0xFF171E2C.toInt()
    val SURFACE_DRAWER: Int = 0xF50D121B.toInt()
    val SCRIM_MODAL: Int = 0xDC000000.toInt()
    val SCRIM_DRAWER: Int = 0x80000000.toInt()

    val BORDER_HAIRLINE_FOCUSED_WHITE: Int = 0x3DFFFFFF
    val BORDER_HAIRLINE_BASE: Int = 0x14FFFFFF
    val BORDER_HAIRLINE_DRAWER: Int = 0x24FFFFFF
    val DIVIDER_SUBTLE: Int = 0x12FFFFFF
    val DOT_INACTIVE: Int = 0x33FFFFFF

    val TEXT_HERO_IDLE: Int = 0xFFE6EDF3.toInt()
    val TEXT_HERO_NIGHT: Int = 0xFF8E99A8.toInt()
    val TEXT_HERO_NIGHT_AMBER: Int = 0xFFD97706.toInt()
    val TEXT_ACTIVE_PEAK: Int = 0xFFF8FAFC.toInt()
    val TEXT_PRIMARY: Int = 0xFFD5DFEC.toInt()
    val TEXT_SECONDARY: Int = 0xFF8B95A5.toInt()
    val TEXT_MUTED: Int = 0xFF5E6878.toInt()

    val STATE_THINKING: Int = 0xFFA78BFA.toInt()
    val STATE_SPEAKING: Int = 0xFF34D399.toInt()
    val STATE_WARNING: Int = 0xFFFBBF24.toInt()
    val STATE_CRITICAL: Int = 0xFFF87171.toInt()
}

enum class AccentPreset(
    val id: String,
    val displayName: String,
    val primaryArgb: Int,
    val glowArgb: Int,
    val surfaceTintArgb: Int
) {
    ORBIT_CYAN(
        id = "orbit_cyan",
        displayName = "Orbit Cyan",
        primaryArgb = 0xFF38BDF8.toInt(),
        glowArgb = 0xFF0EA5E9.toInt(),
        surfaceTintArgb = 0x1F38BDF8
    ),
    ULTRAVIOLET_IRIS(
        id = "ultraviolet_iris",
        displayName = "Ultraviolet Iris",
        primaryArgb = 0xFF818CF8.toInt(),
        glowArgb = 0xFF6366F1.toInt(),
        surfaceTintArgb = 0x1F818CF8
    ),
    EMERALD_PULSE(
        id = "emerald_pulse",
        displayName = "Emerald Pulse",
        primaryArgb = 0xFF34D399.toInt(),
        glowArgb = 0xFF10B981.toInt(),
        surfaceTintArgb = 0x1F34D399
    ),
    AMBER_HORIZON(
        id = "amber_horizon",
        displayName = "Amber Horizon",
        primaryArgb = 0xFFF59E0B.toInt(),
        glowArgb = 0xFFD97706.toInt(),
        surfaceTintArgb = 0x1FF59E0B
    ),
    CORAL_SIGNAL(
        id = "coral_signal",
        displayName = "Coral Signal",
        primaryArgb = 0xFFFB7185.toInt(),
        glowArgb = 0xFFF43F5E.toInt(),
        surfaceTintArgb = 0x1FFB7185
    );

    companion object {
        val DEFAULT: AccentPreset = ORBIT_CYAN

        fun fromId(id: String?): AccentPreset =
            entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

object ColorMath {
    fun withAlpha(argb: Int, alpha: Int): Int =
        (alpha.coerceIn(0, 255) shl 24) or (argb and 0x00FFFFFF)

    fun withAlphaFraction(argb: Int, fraction: Float): Int =
        withAlpha(argb, (fraction.coerceIn(0f, 1f) * 255f).toInt())

    fun scaleAlpha(argb: Int, factor: Float): Int {
        val a = (argb ushr 24) and 0xFF
        val scaled = (a * factor.coerceIn(0f, 1f)).toInt()
        return withAlpha(argb, scaled)
    }

    fun blendOver(baseArgb: Int, overlayArgb: Int, amount: Float): Int =
        lerpArgb(baseArgb, overlayArgb, amount)

    fun lerpArgb(startArgb: Int, endArgb: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        val sa = (startArgb ushr 24) and 0xFF
        val sr = (startArgb ushr 16) and 0xFF
        val sg = (startArgb ushr 8) and 0xFF
        val sb = startArgb and 0xFF

        val ea = (endArgb ushr 24) and 0xFF
        val er = (endArgb ushr 16) and 0xFF
        val eg = (endArgb ushr 8) and 0xFF
        val eb = endArgb and 0xFF

        val a = (sa + (ea - sa) * f).toInt().coerceIn(0, 255)
        val r = (sr + (er - sr) * f).toInt().coerceIn(0, 255)
        val g = (sg + (eg - sg) * f).toInt().coerceIn(0, 255)
        val b = (sb + (eb - sb) * f).toInt().coerceIn(0, 255)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }
}
