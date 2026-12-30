package ai.openbot.satellite.feature.kiosk

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * Android 10+ (`minSdk 29`) runtime implementation of kiosk takeover:
 * - Device-protected SharedPreferences so state survives Direct Boot
 * - `RoleManager` (`ROLE_HOME`) onboarding + runtime-toggleable launcher alias
 * - Optional Device Owner `LockTask` (`setLockTaskFeatures`) with soft-kiosk fallback
 * - Salted SHA-256 admin escape PIN storage
 */
class AndroidKioskController(
    context: Context,
    private val homeAliasComponent: ComponentName,
    private val deviceAdminComponent: ComponentName
) : KioskModeController {

    private val appContext = context.applicationContext
    private val storageContext = appContext.createDeviceProtectedStorageContext()
    private val prefs = storageContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val packageManager = appContext.packageManager
    private val dpm = appContext.getSystemService(DevicePolicyManager::class.java)
    private val roleManager = appContext.getSystemService(RoleManager::class.java)
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    private val activityManager = appContext.getSystemService(ActivityManager::class.java)

    override fun currentStatus(isKeepScreenOnActive: Boolean): KioskStatus {
        val isAliasEnabled = isHomeLauncherAliasEnabled()
        val isRoleHeld = isHomeRoleHeld()
        val isAdminActive = dpm?.isAdminActive(deviceAdminComponent) == true
        val isDeviceOwner = dpm?.isDeviceOwnerApp(appContext.packageName) == true
        val isBatteryIgnored = powerManager?.isIgnoringBatteryOptimizations(appContext.packageName) == true
        val isArmed = isKioskArmed()
        val isPaused = isMaintenancePaused()

        val lockTaskMode = activityManager?.lockTaskModeState ?: ActivityManager.LOCK_TASK_MODE_NONE
        val lockTaskState = when {
            isPaused -> LockTaskModeState.MAINTENANCE_PAUSED
            lockTaskMode == ActivityManager.LOCK_TASK_MODE_LOCKED && isDeviceOwner ->
                LockTaskModeState.DEVICE_OWNER_LOCK_TASK
            lockTaskMode == ActivityManager.LOCK_TASK_MODE_LOCKED ->
                LockTaskModeState.PERMITTED_LOCK_TASK
            lockTaskMode == ActivityManager.LOCK_TASK_MODE_PINNED ->
                LockTaskModeState.SCREEN_PINNED
            isArmed -> LockTaskModeState.FALLBACK_SOFT_KIOSK
            else -> LockTaskModeState.NONE
        }

        return KioskStatus(
            isHomeLauncherAliasEnabled = isAliasEnabled,
            isHomeRoleHeld = isRoleHeld,
            isDeviceAdminActive = isAdminActive,
            isDeviceOwner = isDeviceOwner,
            lockTaskState = lockTaskState,
            isBatteryOptimizationIgnored = isBatteryIgnored,
            isKeepScreenOnActive = isKeepScreenOnActive,
            isKioskArmed = isArmed,
            isMaintenancePaused = isPaused,
            isAdminPinConfigured = isAdminPinConfigured()
        )
    }

    override fun setHomeLauncherEnabled(enabled: Boolean) {
        val newState = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        packageManager.setComponentEnabledSetting(
            homeAliasComponent,
            newState,
            PackageManager.DONT_KILL_APP
        )
        if (!enabled && isDeviceOwner()) {
            runCatching {
                dpm?.clearPackagePersistentPreferredActivities(
                    deviceAdminComponent,
                    appContext.packageName
                )
            }
        }
    }

    override fun setKioskArmed(armed: Boolean) {
        prefs.edit().putBoolean(KEY_KIOSK_ARMED, armed).apply()
    }

    override fun setMaintenancePaused(paused: Boolean) {
        prefs.edit().putBoolean(KEY_MAINTENANCE_PAUSED, paused).apply()
    }

    fun isKioskArmed(): Boolean = prefs.getBoolean(KEY_KIOSK_ARMED, false)

    fun isMaintenancePaused(): Boolean = prefs.getBoolean(KEY_MAINTENANCE_PAUSED, false)

    fun isDeviceOwner(): Boolean = dpm?.isDeviceOwnerApp(appContext.packageName) == true

    fun isHomeRoleHeld(): Boolean = roleManager?.isRoleHeld(RoleManager.ROLE_HOME) == true

    fun isHomeLauncherAliasEnabled(): Boolean {
        val state = packageManager.getComponentEnabledSetting(homeAliasComponent)
        return state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }

    /**
     * Enables the `CATEGORY_HOME` alias first (`DONT_KILL_APP`) so `RoleManager`
     * includes this app as a valid home candidate, then returns the request intent.
     * Returns `null` if the role is already held.
     */
    fun prepareHomeRoleRequestIntent(): Intent? {
        setHomeLauncherEnabled(true)
        if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_HOME)) {
            if (roleManager.isRoleHeld(RoleManager.ROLE_HOME)) {
                return null
            }
            return roleManager.createRequestRoleIntent(RoleManager.ROLE_HOME)
        }
        return createHomeSettingsFallbackIntent()
    }

    /**
     * Direct Settings fallback for MIUI/HyperOS devices where RoleController may cancel silently.
     */
    fun createHomeSettingsFallbackIntent(): Intent =
        Intent(Settings.ACTION_HOME_SETTINGS)

    /**
     * Configures Device Owner policies when available and enters LockTask if appropriate.
     * Returns the resulting [LockTaskEntryAction].
     */
    fun applyLockTaskIfNeeded(
        activity: Activity,
        allowScreenPinningPrompt: Boolean = false
    ): LockTaskEntryAction {
        val deviceOwner = isDeviceOwner()
        if (deviceOwner && dpm != null) {
            configureDeviceOwnerPolicies(dpm)
        }

        val alreadyInLockTask =
            (activityManager?.lockTaskModeState ?: ActivityManager.LOCK_TASK_MODE_NONE) !=
                ActivityManager.LOCK_TASK_MODE_NONE
        val isPermitted = dpm?.isLockTaskPermitted(appContext.packageName) == true

        val decision = LockTaskFeaturePolicy.decideEntry(
            isKioskArmed = isKioskArmed(),
            isMaintenancePaused = isMaintenancePaused(),
            isAlreadyInLockTask = alreadyInLockTask,
            isDeviceOwner = deviceOwner,
            isLockTaskPermitted = isPermitted,
            allowScreenPinningPrompt = allowScreenPinningPrompt
        )

        when (decision) {
            LockTaskEntryAction.ENTER_DEVICE_OWNER_LOCK_TASK,
            LockTaskEntryAction.ENTER_PERMITTED_LOCK_TASK,
            LockTaskEntryAction.ENTER_SCREEN_PINNING -> {
                runCatching { activity.startLockTask() }
            }
            else -> Unit
        }
        return decision
    }

    private fun configureDeviceOwnerPolicies(manager: DevicePolicyManager) {
        val pkg = appContext.packageName
        runCatching {
            manager.setPermissionGrantState(
                deviceAdminComponent,
                pkg,
                Manifest.permission.RECORD_AUDIO,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.setPermissionGrantState(
                    deviceAdminComponent,
                    pkg,
                    Manifest.permission.POST_NOTIFICATIONS,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
            }
        }
        runCatching {
            manager.setLockTaskPackages(deviceAdminComponent, arrayOf(pkg))
            manager.setLockTaskFeatures(
                deviceAdminComponent,
                LockTaskFeaturePolicy.buildFlags(allowGlobalActions = true)
            )
        }
        runCatching {
            val stayAwakePluggedMask =
                BatteryManager.BATTERY_PLUGGED_AC or
                    BatteryManager.BATTERY_PLUGGED_USB or
                    BatteryManager.BATTERY_PLUGGED_WIRELESS
            manager.setGlobalSetting(
                deviceAdminComponent,
                Settings.Global.STAY_ON_WHILE_PLUGGED_IN,
                stayAwakePluggedMask.toString()
            )
        }
        if (isHomeLauncherAliasEnabled()) {
            runCatching {
                val homeFilter = IntentFilter(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addCategory(Intent.CATEGORY_DEFAULT)
                }
                manager.addPersistentPreferredActivity(
                    deviceAdminComponent,
                    homeFilter,
                    homeAliasComponent
                )
            }
        }
    }

    /**
     * Safely pauses kiosk mode, exits LockTask, and disables the `CATEGORY_HOME`
     * alias so the phone can always return to normal Android navigation and Settings.
     */
    fun unlockAndExitKiosk(activity: Activity) {
        setMaintenancePaused(true)
        runCatching { activity.stopLockTask() }
        setHomeLauncherEnabled(false)
    }

    fun armAndResumeKiosk() {
        setMaintenancePaused(false)
        setKioskArmed(true)
    }

    fun isAdminPinConfigured(): Boolean =
        !prefs.getString(KEY_ADMIN_PIN_SALT, null).isNullOrBlank() &&
            !prefs.getString(KEY_ADMIN_PIN_HASH, null).isNullOrBlank()

    fun setAdminPin(pin: String) {
        val salt = AdminPinCodec.generateSaltHex()
        val hash = AdminPinCodec.hashPinHex(pin, salt)
        prefs.edit()
            .putString(KEY_ADMIN_PIN_SALT, salt)
            .putString(KEY_ADMIN_PIN_HASH, hash)
            .apply()
    }

    fun clearAdminPin() {
        prefs.edit()
            .remove(KEY_ADMIN_PIN_SALT)
            .remove(KEY_ADMIN_PIN_HASH)
            .apply()
    }

    fun verifyAdminPin(
        candidatePin: String,
        guard: AdminPinGuard,
        nowElapsedMs: Long
    ): PinVerifyResult = guard.verify(
        candidatePin = candidatePin,
        saltHex = prefs.getString(KEY_ADMIN_PIN_SALT, null),
        expectedHashHex = prefs.getString(KEY_ADMIN_PIN_HASH, null),
        nowElapsedMs = nowElapsedMs
    )

    fun recordBootRecoveryEvent(reason: String, timestampMs: Long) {
        prefs.edit()
            .putString(KEY_PENDING_BOOT_REASON, reason)
            .putLong(KEY_LAST_BOOT_TIMESTAMP_MS, timestampMs)
            .apply()
    }

    fun consumePendingBootRecoveryReason(): String? {
        val reason = prefs.getString(KEY_PENDING_BOOT_REASON, null) ?: return null
        prefs.edit().remove(KEY_PENDING_BOOT_REASON).apply()
        return reason
    }

    companion object {
        private const val PREFS_NAME = "openbot_kiosk_prefs"
        private const val KEY_KIOSK_ARMED = "kiosk_armed"
        private const val KEY_MAINTENANCE_PAUSED = "maintenance_paused"
        private const val KEY_ADMIN_PIN_SALT = "admin_pin_salt"
        private const val KEY_ADMIN_PIN_HASH = "admin_pin_hash"
        private const val KEY_PENDING_BOOT_REASON = "pending_boot_reason"
        private const val KEY_LAST_BOOT_TIMESTAMP_MS = "last_boot_timestamp_ms"
    }
}
