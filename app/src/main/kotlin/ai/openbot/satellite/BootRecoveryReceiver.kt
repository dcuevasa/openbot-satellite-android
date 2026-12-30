package ai.openbot.satellite

import ai.openbot.satellite.feature.kiosk.AndroidKioskController
import ai.openbot.satellite.feature.kiosk.VoiceServiceStartPolicy
import ai.openbot.satellite.feature.kiosk.VoiceServiceStartTrigger
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.UserManager

/**
 * Android 12–15 compliant recovery hook for `LOCKED_BOOT_COMPLETED`,
 * `BOOT_COMPLETED`, and `MY_PACKAGE_REPLACED`.
 *
 * Intentionally NEVER starts [VoiceSatelliteService] directly from the
 * background ([VoiceServiceStartPolicy] rejects background triggers) to avoid
 * `ForegroundServiceStartNotAllowedException` and API 34–35 microphone rules.
 */
class BootRecoveryReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val trigger = when (action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED -> VoiceServiceStartTrigger.BOOT_COMPLETED_BROADCAST
            Intent.ACTION_MY_PACKAGE_REPLACED -> VoiceServiceStartTrigger.PACKAGE_REPLACED_BROADCAST
            else -> return
        }

        // Guarded by policy: background broadcasts must never launch the mic FGS directly.
        VoiceServiceStartPolicy.evaluate(
            trigger = trigger,
            isActivityResumedAndVisible = false,
            hasRecordAudioPermission = false,
            isServiceAlreadyRunning = VoiceSatelliteService.isRunning(),
            isMaintenancePaused = false
        )

        val kioskController = AndroidKioskController(
            context = context,
            homeAliasComponent = ComponentName(context, MainActivity.KIOSK_HOME_LAUNCHER_ALIAS),
            deviceAdminComponent = ComponentName(context, KioskDeviceAdminReceiver::class.java)
        )
        kioskController.recordBootRecoveryEvent(action, System.currentTimeMillis())

        val status = kioskController.currentStatus(isKeepScreenOnActive = false)
        if (status.isMaintenancePaused) {
            return
        }

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }

        var launchedDirectly = false
        if (status.isDeviceOwner) {
            launchedDirectly = runCatching {
                context.startActivity(launchIntent)
                true
            }.getOrDefault(false)
        }

        val userManager = context.getSystemService(UserManager::class.java)
        val isUserUnlocked = userManager?.isUserUnlocked == true
        val needsPromptNotification =
            !launchedDirectly && !status.isHomeRoleHeld && !status.isHomeLauncherAliasEnabled

        if (needsPromptNotification && isUserUnlocked) {
            postRecoveryNotification(context, launchIntent)
        }
    }

    private fun postRecoveryNotification(context: Context, launchIntent: Intent) {
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                RECOVERY_CHANNEL_ID,
                context.getString(R.string.recovery_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            )
            manager.createNotificationChannel(channel)

            val pendingIntent = PendingIntent.getActivity(
                context,
                RECOVERY_NOTIFICATION_ID,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = Notification.Builder(context, RECOVERY_CHANNEL_ID)
                .setContentTitle(context.getString(R.string.recovery_notification_title))
                .setContentText(context.getString(R.string.recovery_notification_text))
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(pendingIntent)
                .setFullScreenIntent(pendingIntent, true)
                .setAutoCancel(true)
                .build()

            manager.notify(RECOVERY_NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val RECOVERY_CHANNEL_ID = "openbot_satellite_recovery"
        const val RECOVERY_NOTIFICATION_ID = 1002

        fun cancelRecoveryNotification(context: Context) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)
                    ?.cancel(RECOVERY_NOTIFICATION_ID)
            }
        }
    }
}
