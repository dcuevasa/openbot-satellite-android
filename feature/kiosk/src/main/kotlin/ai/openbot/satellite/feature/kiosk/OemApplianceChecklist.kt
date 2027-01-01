package ai.openbot.satellite.feature.kiosk

data class OemChecklistItem(
    val id: String,
    val title: String,
    val instructions: String
)

/**
 * Provides OEM-specific background retention and 80% charge-limit steps for
 * dedicated 24/7 plugged-in Android mounts.
 */
object OemGuidanceResolver {

    fun checklistForManufacturer(manufacturer: String): List<OemChecklistItem> {
        val normalized = manufacturer.trim().lowercase()
        return when {
            normalized.contains("xiaomi") ||
                normalized.contains("redmi") ||
                normalized.contains("poco") -> listOf(
                OemChecklistItem(
                    id = "xiaomi_autostart",
                    title = "Enable Autostart",
                    instructions = "Settings > Apps > Permissions > Background autostart > enable Reboot Assistant."
                ),
                OemChecklistItem(
                    id = "xiaomi_battery",
                    title = "Set Battery Saver to No restrictions",
                    instructions = "App info > Battery saver > select No restrictions so MIUI/HyperOS does not kill the service."
                ),
                OemChecklistItem(
                    id = "xiaomi_lock_recents",
                    title = "Lock in Recents",
                    instructions = "Open Recents, long-press Reboot Assistant, and tap the padlock icon."
                ),
                OemChecklistItem(
                    id = "xiaomi_home_fallback",
                    title = "Verify Default Home Launcher",
                    instructions = "If the Role prompt cancels silently, set manually in Settings > Home screen > Default launcher."
                ),
                OemChecklistItem(
                    id = "xiaomi_charge_limit",
                    title = "Enable 80% Battery Protection",
                    instructions = "Settings > Battery > Battery protection > enable Smart Charging / 80% limit for 24/7 wall power."
                )
            )

            normalized.contains("samsung") -> listOf(
                OemChecklistItem(
                    id = "samsung_battery",
                    title = "Unrestricted Battery Usage",
                    instructions = "App info > Battery > select Unrestricted."
                ),
                OemChecklistItem(
                    id = "samsung_sleeping_apps",
                    title = "Disable Sleeping Apps",
                    instructions = "Device care > Battery > Background usage limits > turn off Put unused apps to sleep and add Reboot Assistant to Never auto sleeping."
                ),
                OemChecklistItem(
                    id = "samsung_charge_limit",
                    title = "Enable Protect Battery (80%)",
                    instructions = "Settings > Battery > Battery protection > select Maximum (80% cap) for continuous charging."
                )
            )

            normalized.contains("google") -> listOf(
                OemChecklistItem(
                    id = "pixel_battery",
                    title = "Unrestricted Battery Usage",
                    instructions = "App info > App battery usage > select Unrestricted."
                ),
                OemChecklistItem(
                    id = "pixel_charge_limit",
                    title = "Enable Charging Optimization (80%)",
                    instructions = "Settings > Battery > Charging optimization > select Limit to 80%."
                )
            )

            normalized.contains("oneplus") ||
                normalized.contains("oppo") ||
                normalized.contains("realme") -> listOf(
                OemChecklistItem(
                    id = "oplus_battery",
                    title = "Allow Background Activity",
                    instructions = "App info > Battery usage > enable Allow background activity and Allow auto-launch."
                ),
                OemChecklistItem(
                    id = "oplus_charge_limit",
                    title = "Enable 80% Charging Limit",
                    instructions = "Settings > Battery > Battery health > enable Charging limit (80%) for 24/7 mounts."
                )
            )

            else -> listOf(
                OemChecklistItem(
                    id = "generic_battery",
                    title = "Disable Battery Optimization",
                    instructions = "Settings > Apps > Reboot Assistant > Battery > set to Unrestricted / Don't optimize."
                ),
                OemChecklistItem(
                    id = "generic_home",
                    title = "Set as Default Home Launcher",
                    instructions = "Settings > Apps > Default apps > Home app > select Reboot Assistant for automatic boot recovery."
                ),
                OemChecklistItem(
                    id = "generic_charge_limit",
                    title = "Enable 80% Charge Limit (if supported)",
                    instructions = "Turn on OEM battery protection / 80% cap and use a ventilated mount to prevent battery swelling."
                )
            )
        }
    }
}
