package ai.openbot.satellite.feature.kiosk

import ai.openbot.satellite.core.contracts.PerformanceTier
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

enum class PowerSource {
    AC,
    USB,
    WIRELESS,
    DOCK,
    UNPLUGGED
}

enum class ThermalSeverity {
    NOMINAL,
    LIGHT,
    MODERATE,
    SEVERE,
    CRITICAL
}

enum class PowerAlertKind {
    AC_POWER_LOST,
    LOW_BATTERY_UNPLUGGED,
    BATTERY_TEMP_WARN_40C,
    BATTERY_TEMP_CRITICAL_45C,
    THERMAL_THROTTLE_ACTIVE
}

data class PowerTelemetrySnapshot(
    val powerSource: PowerSource,
    val isPluggedIn: Boolean,
    val isCharging: Boolean,
    val batteryPercent: Int,
    val batteryTempCelsius: Float,
    val platformThermalStatus: Int,
    val effectiveThermalSeverity: ThermalSeverity
)

data class ThermalMitigationDecision(
    val snapshot: PowerTelemetrySnapshot,
    val baseTier: PerformanceTier,
    val effectiveTier: PerformanceTier,
    val screenBrightnessCap: Float?,
    val activeAlerts: Set<PowerAlertKind>,
    val newlyTriggeredAlerts: Set<PowerAlertKind>
)

/**
 * Combines Android Thermal HAL 2.0 (`PowerManager.THERMAL_STATUS_*`) with battery
 * temperature so 24/7 plugged-in mounts stay cool even when OEM HALs are stubbed.
 */
object ApplianceThermalAndPowerPolicy {
    const val BATTERY_TEMP_WARN_C: Float = 40.0f
    const val BATTERY_TEMP_CRITICAL_C: Float = 45.0f
    const val LOW_BATTERY_ALERT_PERCENT: Int = 15
    const val MODERATE_BRIGHTNESS_CAP: Float = 0.35f
    const val SEVERE_BRIGHTNESS_CAP: Float = 0.12f

    fun mapPlatformThermalStatus(thermalStatus: Int): ThermalSeverity = when {
        thermalStatus <= 0 -> ThermalSeverity.NOMINAL
        thermalStatus == 1 -> ThermalSeverity.LIGHT
        thermalStatus == 2 -> ThermalSeverity.MODERATE
        thermalStatus == 3 -> ThermalSeverity.SEVERE
        else -> ThermalSeverity.CRITICAL
    }

    fun evaluate(
        powerSource: PowerSource,
        isCharging: Boolean,
        batteryPercent: Int,
        batteryTempCelsius: Float,
        platformThermalStatus: Int,
        baseTier: PerformanceTier,
        previousAlerts: Set<PowerAlertKind> = emptySet(),
        expectAlwaysPluggedIn: Boolean = true
    ): ThermalMitigationDecision {
        val isPluggedIn = powerSource != PowerSource.UNPLUGGED
        val halSeverity = mapPlatformThermalStatus(platformThermalStatus)
        val tempSeverity = when {
            batteryTempCelsius >= BATTERY_TEMP_CRITICAL_C -> ThermalSeverity.CRITICAL
            batteryTempCelsius >= BATTERY_TEMP_WARN_C -> ThermalSeverity.MODERATE
            else -> ThermalSeverity.NOMINAL
        }
        val effectiveSeverity = if (tempSeverity.ordinal > halSeverity.ordinal) tempSeverity else halSeverity

        val effectiveTier = when (effectiveSeverity) {
            ThermalSeverity.NOMINAL, ThermalSeverity.LIGHT -> baseTier
            ThermalSeverity.MODERATE -> stepDownOneTier(baseTier)
            ThermalSeverity.SEVERE, ThermalSeverity.CRITICAL -> PerformanceTier.TIER_0_ULTRA_LIGHT
        }

        val brightnessCap = when (effectiveSeverity) {
            ThermalSeverity.NOMINAL, ThermalSeverity.LIGHT -> null
            ThermalSeverity.MODERATE -> MODERATE_BRIGHTNESS_CAP
            ThermalSeverity.SEVERE, ThermalSeverity.CRITICAL -> SEVERE_BRIGHTNESS_CAP
        }

        val activeAlerts = buildSet {
            if (expectAlwaysPluggedIn && !isPluggedIn) {
                add(PowerAlertKind.AC_POWER_LOST)
            }
            if (!isPluggedIn && batteryPercent in 0..LOW_BATTERY_ALERT_PERCENT) {
                add(PowerAlertKind.LOW_BATTERY_UNPLUGGED)
            }
            if (batteryTempCelsius >= BATTERY_TEMP_CRITICAL_C) {
                add(PowerAlertKind.BATTERY_TEMP_CRITICAL_45C)
            } else if (batteryTempCelsius >= BATTERY_TEMP_WARN_C) {
                add(PowerAlertKind.BATTERY_TEMP_WARN_40C)
            }
            if (effectiveSeverity.ordinal >= ThermalSeverity.MODERATE.ordinal) {
                add(PowerAlertKind.THERMAL_THROTTLE_ACTIVE)
            }
        }

        val snapshot = PowerTelemetrySnapshot(
            powerSource = powerSource,
            isPluggedIn = isPluggedIn,
            isCharging = isCharging,
            batteryPercent = batteryPercent.coerceIn(0, 100),
            batteryTempCelsius = batteryTempCelsius,
            platformThermalStatus = platformThermalStatus,
            effectiveThermalSeverity = effectiveSeverity
        )

        return ThermalMitigationDecision(
            snapshot = snapshot,
            baseTier = baseTier,
            effectiveTier = effectiveTier,
            screenBrightnessCap = brightnessCap,
            activeAlerts = activeAlerts,
            newlyTriggeredAlerts = activeAlerts - previousAlerts
        )
    }

    private fun stepDownOneTier(tier: PerformanceTier): PerformanceTier = when (tier) {
        PerformanceTier.TIER_2_HIGH_CRAFT -> PerformanceTier.TIER_1_BALANCED
        PerformanceTier.TIER_1_BALANCED -> PerformanceTier.TIER_0_ULTRA_LIGHT
        PerformanceTier.TIER_0_ULTRA_LIGHT -> PerformanceTier.TIER_0_ULTRA_LIGHT
    }
}

/**
 * Runtime monitor using `PowerManager.OnThermalStatusChangedListener` (guaranteed API 29+)
 * and `ACTION_BATTERY_CHANGED` broadcasts for 24/7 plugged-in telemetry and throttling.
 */
class AppliancePowerThermalMonitor(
    context: Context,
    private val baseTierProvider: () -> PerformanceTier,
    private val onDecision: (ThermalMitigationDecision) -> Unit
) {
    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(PowerManager::class.java)

    private var isStarted = false
    private var lastThermalStatus = 0
    private var lastPowerSource = PowerSource.AC
    private var lastIsCharging = false
    private var lastBatteryPercent = 100
    private var lastBatteryTempC = 25.0f
    private var previousAlerts: Set<PowerAlertKind> = emptySet()

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        lastThermalStatus = status
        emitDecision()
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_BATTERY_CHANGED) {
                parseBatteryIntent(intent)
                emitDecision()
            }
        }
    }

    fun start() {
        if (isStarted) return
        isStarted = true

        lastThermalStatus = powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        powerManager?.addThermalStatusListener(appContext.mainExecutor, thermalListener)

        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val stickyIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(batteryReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            appContext.registerReceiver(batteryReceiver, filter)
        }
        if (stickyIntent != null) {
            parseBatteryIntent(stickyIntent)
        }
        emitDecision()
    }

    fun stop() {
        if (!isStarted) return
        isStarted = false
        runCatching { powerManager?.removeThermalStatusListener(thermalListener) }
        runCatching { appContext.unregisterReceiver(batteryReceiver) }
    }

    private fun parseBatteryIntent(intent: Intent) {
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        lastPowerSource = when {
            (plugged and BatteryManager.BATTERY_PLUGGED_AC) != 0 -> PowerSource.AC
            (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0 -> PowerSource.USB
            (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 -> PowerSource.WIRELESS
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                (plugged and BatteryManager.BATTERY_PLUGGED_DOCK) != 0 -> PowerSource.DOCK
            else -> PowerSource.UNPLUGGED
        }

        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        lastIsCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level >= 0 && scale > 0) {
            lastBatteryPercent = ((level * 100f) / scale.toFloat()).toInt().coerceIn(0, 100)
        }

        val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
        if (tempTenths > 0) {
            lastBatteryTempC = tempTenths / 10.0f
        }
    }

    private fun emitDecision() {
        val decision = ApplianceThermalAndPowerPolicy.evaluate(
            powerSource = lastPowerSource,
            isCharging = lastIsCharging,
            batteryPercent = lastBatteryPercent,
            batteryTempCelsius = lastBatteryTempC,
            platformThermalStatus = lastThermalStatus,
            baseTier = baseTierProvider(),
            previousAlerts = previousAlerts
        )
        previousAlerts = decision.activeAlerts
        onDecision(decision)
    }
}
