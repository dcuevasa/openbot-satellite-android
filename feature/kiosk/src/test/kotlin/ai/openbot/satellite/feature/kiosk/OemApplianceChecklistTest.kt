package ai.openbot.satellite.feature.kiosk

import org.junit.Assert.assertTrue
import org.junit.Test

class OemApplianceChecklistTest {

    @Test
    fun xiaomiChecklistIncludesAutostartHomeFallbackAndChargeLimit() {
        val items = OemGuidanceResolver.checklistForManufacturer("Xiaomi")
        val ids = items.map { it.id }.toSet()
        assertTrue("xiaomi_autostart" in ids)
        assertTrue("xiaomi_battery" in ids)
        assertTrue("xiaomi_home_fallback" in ids)
        assertTrue("xiaomi_charge_limit" in ids)
    }

    @Test
    fun samsungAndGoogleIncludeChargeLimitGuidance() {
        val samsungIds = OemGuidanceResolver.checklistForManufacturer("Samsung").map { it.id }.toSet()
        assertTrue("samsung_charge_limit" in samsungIds)

        val googleIds = OemGuidanceResolver.checklistForManufacturer("Google").map { it.id }.toSet()
        assertTrue("pixel_charge_limit" in googleIds)
    }

    @Test
    fun unknownManufacturerFallsBackToGenericChecklist() {
        val items = OemGuidanceResolver.checklistForManufacturer("AcmePhone")
        assertTrue(items.any { it.id == "generic_battery" })
        assertTrue(items.any { it.id == "generic_charge_limit" })
    }
}
