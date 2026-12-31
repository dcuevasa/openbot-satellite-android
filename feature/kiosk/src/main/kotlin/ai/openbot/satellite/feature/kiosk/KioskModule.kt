package ai.openbot.satellite.feature.kiosk

/**
 * Runtime mode representing how strongly the 24/7 appliance surface is pinned.
 */
enum class LockTaskModeState {
    NONE,
    DEVICE_OWNER_LOCK_TASK,
    PERMITTED_LOCK_TASK,
    SCREEN_PINNED,
    FALLBACK_SOFT_KIOSK,
    MAINTENANCE_PAUSED
}

/**
 * Snapshot of kiosk takeover, permissions, and safety escape-hatch state.
 */
data class KioskStatus(
    val isHomeLauncherAliasEnabled: Boolean,
    val isHomeRoleHeld: Boolean,
    val isDeviceAdminActive: Boolean,
    val isDeviceOwner: Boolean,
    val lockTaskState: LockTaskModeState,
    val isBatteryOptimizationIgnored: Boolean,
    val isKeepScreenOnActive: Boolean,
    val isKioskArmed: Boolean,
    val isMaintenancePaused: Boolean,
    val isAdminPinConfigured: Boolean
)

/**
 * Platform-independent contract for controlling dedicated 24/7 appliance mode.
 */
interface KioskModeController {
    fun currentStatus(isKeepScreenOnActive: Boolean = true): KioskStatus
    fun setHomeLauncherEnabled(enabled: Boolean)
    fun setKioskArmed(armed: Boolean)
    fun setMaintenancePaused(paused: Boolean)
}
