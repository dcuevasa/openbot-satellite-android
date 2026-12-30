package ai.openbot.satellite.feature.kiosk

import ai.openbot.satellite.core.contracts.PerformanceTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerAndThermalPolicyTest {

    @Test
    fun nominalPluggedInPreservesBaseTierWithoutAlerts() {
        val decision = ApplianceThermalAndPowerPolicy.evaluate(
            powerSource = PowerSource.AC,
            isCharging = false,
            batteryPercent = 80,
            batteryTempCelsius = 29.0f,
            platformThermalStatus = 0,
            baseTier = PerformanceTier.TIER_2_HIGH_CRAFT
        )
        assertEquals(PerformanceTier.TIER_2_HIGH_CRAFT, decision.effectiveTier)
        assertNull(decision.screenBrightnessCap)
        assertTrue(decision.activeAlerts.isEmpty())
    }

    @Test
    fun moderateBatteryTempStepsDownTierEvenWhenHalIsNominal() {
        val decision = ApplianceThermalAndPowerPolicy.evaluate(
            powerSource = PowerSource.AC,
            isCharging = true,
            batteryPercent = 70,
            batteryTempCelsius = 41.5f,
            platformThermalStatus = 0,
            baseTier = PerformanceTier.TIER_2_HIGH_CRAFT
        )
        assertEquals(ThermalSeverity.MODERATE, decision.snapshot.effectiveThermalSeverity)
        assertEquals(PerformanceTier.TIER_1_BALANCED, decision.effectiveTier)
        assertEquals(ApplianceThermalAndPowerPolicy.MODERATE_BRIGHTNESS_CAP, decision.screenBrightnessCap)
        assertTrue(PowerAlertKind.BATTERY_TEMP_WARN_40C in decision.activeAlerts)
        assertTrue(PowerAlertKind.THERMAL_THROTTLE_ACTIVE in decision.activeAlerts)
    }

    @Test
    fun criticalTempOrSevereHalDropsToUltraLightTier() {
        val decision = ApplianceThermalAndPowerPolicy.evaluate(
            powerSource = PowerSource.USB,
            isCharging = true,
            batteryPercent = 55,
            batteryTempCelsius = 46.0f,
            platformThermalStatus = 3,
            baseTier = PerformanceTier.TIER_2_HIGH_CRAFT
        )
        assertEquals(ThermalSeverity.CRITICAL, decision.snapshot.effectiveThermalSeverity)
        assertEquals(PerformanceTier.TIER_0_ULTRA_LIGHT, decision.effectiveTier)
        assertEquals(ApplianceThermalAndPowerPolicy.SEVERE_BRIGHTNESS_CAP, decision.screenBrightnessCap)
        assertTrue(PowerAlertKind.BATTERY_TEMP_CRITICAL_45C in decision.activeAlerts)
    }

    @Test
    fun acLossAndLowBatteryRaiseNewlyTriggeredAlertsOnce() {
        val unplugged = ApplianceThermalAndPowerPolicy.evaluate(
            powerSource = PowerSource.UNPLUGGED,
            isCharging = false,
            batteryPercent = 12,
            batteryTempCelsius = 30.0f,
            platformThermalStatus = 0,
            baseTier = PerformanceTier.TIER_1_BALANCED
        )
        assertTrue(PowerAlertKind.AC_POWER_LOST in unplugged.newlyTriggeredAlerts)
        assertTrue(PowerAlertKind.LOW_BATTERY_UNPLUGGED in unplugged.newlyTriggeredAlerts)

        val repeat = ApplianceThermalAndPowerPolicy.evaluate(
            powerSource = PowerSource.UNPLUGGED,
            isCharging = false,
            batteryPercent = 11,
            batteryTempCelsius = 30.0f,
            platformThermalStatus = 0,
            baseTier = PerformanceTier.TIER_1_BALANCED,
            previousAlerts = unplugged.activeAlerts
        )
        assertTrue(repeat.newlyTriggeredAlerts.isEmpty())
    }
}
