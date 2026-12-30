package ai.openbot.satellite.feature.kiosk

/**
 * Mirrors AOSP DevicePolicyManager.LOCK_TASK_FEATURE_* bit constants so policy
 * validation runs on the JVM without Robolectric.
 */
object LockTaskFeatureFlags {
    const val FEATURE_NONE: Int = 0
    const val FEATURE_SYSTEM_INFO: Int = 1
    const val FEATURE_NOTIFICATIONS: Int = 1 shl 1
    const val FEATURE_HOME: Int = 1 shl 2
    const val FEATURE_OVERVIEW: Int = 1 shl 3
    const val FEATURE_GLOBAL_ACTIONS: Int = 1 shl 4
    const val FEATURE_KEYGUARD: Int = 1 shl 5

    const val KNOWN_FLAGS_MASK: Int =
        FEATURE_SYSTEM_INFO or
            FEATURE_NOTIFICATIONS or
            FEATURE_HOME or
            FEATURE_OVERVIEW or
            FEATURE_GLOBAL_ACTIONS or
            FEATURE_KEYGUARD
}

enum class LockTaskEntryAction {
    ENTER_DEVICE_OWNER_LOCK_TASK,
    ENTER_PERMITTED_LOCK_TASK,
    ENTER_SCREEN_PINNING,
    USE_SOFT_KIOSK_FALLBACK,
    SKIP_ALREADY_LOCKED,
    SKIP_NOT_ARMED,
    SKIP_MAINTENANCE_PAUSED
}

/**
 * Pure policy helpers for Device Owner `setLockTaskFeatures()` and graceful
 * non-Device-Owner fallback so phones never crash or brick in kiosk mode.
 */
object LockTaskFeaturePolicy {

    /**
     * Builds a valid `setLockTaskFeatures` bitmask.
     *
     * Default appliance configuration exposes only the emergency hardware power
     * menu (`FEATURE_GLOBAL_ACTIONS`) while blocking Home, Recents, notifications,
     * status bar, and keyguard.
     */
    fun buildFlags(
        allowGlobalActions: Boolean = true,
        allowHomeInLockTask: Boolean = false,
        allowNotifications: Boolean = false,
        allowOverview: Boolean = false,
        allowSystemInfo: Boolean = false,
        allowKeyguard: Boolean = false
    ): Int {
        var flags = LockTaskFeatureFlags.FEATURE_NONE
        if (allowGlobalActions) flags = flags or LockTaskFeatureFlags.FEATURE_GLOBAL_ACTIONS
        if (allowHomeInLockTask) flags = flags or LockTaskFeatureFlags.FEATURE_HOME
        if (allowNotifications) flags = flags or LockTaskFeatureFlags.FEATURE_NOTIFICATIONS
        if (allowOverview) flags = flags or LockTaskFeatureFlags.FEATURE_OVERVIEW
        if (allowSystemInfo) flags = flags or LockTaskFeatureFlags.FEATURE_SYSTEM_INFO
        if (allowKeyguard) flags = flags or LockTaskFeatureFlags.FEATURE_KEYGUARD
        return sanitizeFlags(flags)
    }

    /**
     * Enforces AOSP `setLockTaskFeatures` invariants: requesting `NOTIFICATIONS`
     * or `OVERVIEW` without `HOME` throws `IllegalArgumentException` on Android 9+.
     */
    fun sanitizeFlags(rawFlags: Int): Int {
        var flags = rawFlags and LockTaskFeatureFlags.KNOWN_FLAGS_MASK
        val requiresHome = (flags and (LockTaskFeatureFlags.FEATURE_NOTIFICATIONS or LockTaskFeatureFlags.FEATURE_OVERVIEW)) != 0
        if (requiresHome) {
            flags = flags or LockTaskFeatureFlags.FEATURE_HOME
        }
        return flags
    }

    /**
     * Chooses the safest LockTask entry action for the current device privileges.
     * Screen pinning prompts are never launched automatically unless explicitly enabled.
     */
    fun decideEntry(
        isKioskArmed: Boolean,
        isMaintenancePaused: Boolean,
        isAlreadyInLockTask: Boolean,
        isDeviceOwner: Boolean,
        isLockTaskPermitted: Boolean,
        allowScreenPinningPrompt: Boolean = false
    ): LockTaskEntryAction {
        if (isMaintenancePaused) return LockTaskEntryAction.SKIP_MAINTENANCE_PAUSED
        if (!isKioskArmed) return LockTaskEntryAction.SKIP_NOT_ARMED
        if (isAlreadyInLockTask) return LockTaskEntryAction.SKIP_ALREADY_LOCKED
        if (isDeviceOwner) return LockTaskEntryAction.ENTER_DEVICE_OWNER_LOCK_TASK
        if (isLockTaskPermitted) return LockTaskEntryAction.ENTER_PERMITTED_LOCK_TASK
        if (allowScreenPinningPrompt) return LockTaskEntryAction.ENTER_SCREEN_PINNING
        return LockTaskEntryAction.USE_SOFT_KIOSK_FALLBACK
    }
}

data class CrashDecision(
    val updatedTimestampsMs: List<Long>,
    val allowAutoRestart: Boolean
)

/**
 * Rolling-window circuit breaker that halts automatic kiosk restarts when the app
 * crashes repeatedly, preventing inescapable crash loops on dedicated mounts.
 */
class CrashLoopCircuitBreaker(
    private val maxCrashesInWindow: Int = 3,
    private val windowMs: Long = 60_000L
) {
    init {
        require(maxCrashesInWindow > 0) { "maxCrashesInWindow must be positive." }
        require(windowMs > 0L) { "windowMs must be positive." }
    }

    fun recordCrashAndCheckShouldAutoRestart(
        previousTimestampsMs: List<Long>,
        nowMs: Long
    ): CrashDecision {
        val cutoff = nowMs - windowMs
        val recent = previousTimestampsMs.filter { it in cutoff..nowMs } + nowMs
        return CrashDecision(
            updatedTimestampsMs = recent,
            allowAutoRestart = recent.size < maxCrashesInWindow
        )
    }
}
