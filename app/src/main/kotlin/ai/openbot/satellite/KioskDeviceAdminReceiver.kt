package ai.openbot.satellite

import android.app.admin.DeviceAdminReceiver

/**
 * Enables optional ADB Device Owner enrollment on dedicated wall-powered phones:
 * `adb shell dpm set-device-owner ai.openbot.satellite/.KioskDeviceAdminReceiver`
 */
class KioskDeviceAdminReceiver : DeviceAdminReceiver()
