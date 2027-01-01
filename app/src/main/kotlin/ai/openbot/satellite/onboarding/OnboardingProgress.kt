package ai.openbot.satellite.onboarding

import android.content.Context
import android.content.SharedPreferences

enum class OnboardingStep(val title: String) {
    WELCOME("Microphone"),
    WAKE("Wake phrase"),
    PAIR("Pair"),
    TEST("Test"),
    HOME("Home screen"),
    DONE("Done");

    fun next(): OnboardingStep = entries[(ordinal + 1).coerceAtMost(entries.lastIndex)]
    fun previous(): OnboardingStep = entries[(ordinal - 1).coerceAtLeast(0)]
}

enum class GatewayStatus(val label: String) {
    NOT_PAIRED("Not paired"),
    SAVED_OFFLINE("Saved \u2022 Offline"),
    CONNECTED("Connected")
}

/** Non-secret progress that survives process death. Tokens and raw payloads are never kept here. */
class OnboardingProgress(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("orbit_onboarding", Context.MODE_PRIVATE)
    )

    var step: OnboardingStep
        get() = OnboardingStep.entries.firstOrNull { it.name == prefs.getString("step", null) } ?: OnboardingStep.WELCOME
        set(value) = prefs.edit().putString("step", value.name).apply()

    var status: GatewayStatus
        get() = GatewayStatus.entries.firstOrNull { it.name == prefs.getString("status", null) } ?: GatewayStatus.NOT_PAIRED
        set(value) = prefs.edit().putString("status", value.name).apply()

    /** Set on finishing or on "Exit setup"; setup then opens only from Hub & Voice. */
    var dismissed: Boolean
        get() = prefs.getBoolean("dismissed", false)
        set(value) = prefs.edit().putBoolean("dismissed", value).apply()

    /** An unfinished setup resumes, even though pairing has already saved a Gateway by then. */
    fun shouldRunFirstTime(hasConfiguredGateway: Boolean): Boolean =
        !dismissed && (prefs.contains("step") || !hasConfiguredGateway)

    fun reset() = prefs.edit().clear().apply()
}
