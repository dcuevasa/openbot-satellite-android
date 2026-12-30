package ai.openbot.satellite.feature.kiosk

/**
 * Defines dedicated 24/7 phone takeover capabilities:
 * - Default Home Launcher alias toggle (`CATEGORY_HOME`)
 * - Device Owner LockTask enrollment (`dpm set-device-owner`)
 * - Boot & power-loss recovery orchestration
 * - OEM battery/autostart checklist status
 *
 * Concrete Android runtime implementation lands in Milestone M1.
 */
data class KioskStatus(
    val isHomeLauncherEnabled: Boolean,
    val isDeviceOwner: Boolean,
    val isBatteryOptimizationIgnored: Boolean,
    val isWakeLockActive: Boolean
)

interface KioskModeController {
    fun currentStatus(): KioskStatus
    fun setHomeLauncherEnabled(enabled: Boolean)
}
