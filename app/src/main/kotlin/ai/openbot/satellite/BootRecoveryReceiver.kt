package ai.openbot.satellite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Placeholder recovery hook for BOOT_COMPLETED and MY_PACKAGE_REPLACED.
 *
 * Intentionally does NOT start VoiceSatelliteService directly from the
 * background to comply with Android 12–15 ForegroundServiceStartNotAllowed
 * and API 34–35 while-in-use microphone rules. Full Home Launcher / Device
 * Owner LockTask recovery orchestration lands in Milestone M1.
 */
class BootRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        // Recovery state persistence & notification prompt will be wired in M1.
    }
}
