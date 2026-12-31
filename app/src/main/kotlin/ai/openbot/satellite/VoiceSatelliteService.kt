package ai.openbot.satellite

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

enum class ServiceRuntimeState {
    STOPPED,
    RUNNING_FOREGROUND,
    DEFERRED_NO_MIC_PERMISSION,
    DEFERRED_FOREGROUND_RESTRICTED
}

/**
 * Android 10–15 safe foreground microphone service.
 *
 * NOTE: On Android 14–15 (API 34–35), microphone foreground services must be
 * started from a visible foreground UI state (e.g. MainActivity.onResume after
 * Default Home Launcher / Device Owner boot recovery), never directly inside
 * BOOT_COMPLETED. `ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE` is passed
 * starting on API 30 (`Build.VERSION_CODES.R`).
 */
class VoiceSatelliteService : Service() {

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SATELLITE) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            updateRuntimeState(ServiceRuntimeState.STOPPED)
            return START_NOT_STICKY
        }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            updateRuntimeState(ServiceRuntimeState.DEFERRED_NO_MIC_PERMISSION)
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            updateRuntimeState(ServiceRuntimeState.RUNNING_FOREGROUND)
            START_STICKY
        } catch (_: RuntimeException) {
            updateRuntimeState(ServiceRuntimeState.DEFERRED_FOREGROUND_RESTRICTED)
            stopSelf()
            START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        if (runtimeState == ServiceRuntimeState.RUNNING_FOREGROUND) {
            updateRuntimeState(ServiceRuntimeState.STOPPED)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

    companion object {
        const val ACTION_STOP_SATELLITE = "ai.openbot.satellite.action.STOP_SATELLITE"
        private const val CHANNEL_ID = "openbot_satellite_voice"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var runtimeState: ServiceRuntimeState = ServiceRuntimeState.STOPPED
            private set

        private val stateListeners = java.util.concurrent.CopyOnWriteArraySet<(ServiceRuntimeState) -> Unit>()

        fun addStateListener(listener: (ServiceRuntimeState) -> Unit) {
            stateListeners.add(listener)
        }

        fun removeStateListener(listener: (ServiceRuntimeState) -> Unit) {
            stateListeners.remove(listener)
        }

        private fun updateRuntimeState(next: ServiceRuntimeState) {
            if (runtimeState == next) return
            runtimeState = next
            for (listener in stateListeners) {
                listener(next)
            }
        }

        fun isRunning(): Boolean = runtimeState == ServiceRuntimeState.RUNNING_FOREGROUND
    }
}
