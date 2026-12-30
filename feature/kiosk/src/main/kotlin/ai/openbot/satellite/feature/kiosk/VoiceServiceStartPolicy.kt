package ai.openbot.satellite.feature.kiosk

enum class VoiceServiceStartTrigger {
    ACTIVITY_ON_RESUME,
    PERMISSION_GRANTED_CALLBACK,
    USER_MANUAL_ACTION,
    BOOT_COMPLETED_BROADCAST,
    PACKAGE_REPLACED_BROADCAST
}

enum class VoiceServiceStartDecision {
    START_ALLOWED,
    BLOCKED_BACKGROUND_TRIGGER,
    DEFER_ACTIVITY_NOT_VISIBLE,
    DEFER_MISSING_MIC_PERMISSION,
    SKIP_ALREADY_RUNNING,
    SKIP_MAINTENANCE_PAUSED
}

/**
 * Guards microphone foreground-service starts for Android 12–15 compliance:
 * `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED` broadcasts must never launch
 * `FOREGROUND_SERVICE_TYPE_MICROPHONE` directly.
 */
object VoiceServiceStartPolicy {

    fun evaluate(
        trigger: VoiceServiceStartTrigger,
        isActivityResumedAndVisible: Boolean,
        hasRecordAudioPermission: Boolean,
        isServiceAlreadyRunning: Boolean,
        isMaintenancePaused: Boolean
    ): VoiceServiceStartDecision {
        if (trigger == VoiceServiceStartTrigger.BOOT_COMPLETED_BROADCAST ||
            trigger == VoiceServiceStartTrigger.PACKAGE_REPLACED_BROADCAST
        ) {
            return VoiceServiceStartDecision.BLOCKED_BACKGROUND_TRIGGER
        }
        if (isMaintenancePaused) return VoiceServiceStartDecision.SKIP_MAINTENANCE_PAUSED
        if (!isActivityResumedAndVisible) return VoiceServiceStartDecision.DEFER_ACTIVITY_NOT_VISIBLE
        if (!hasRecordAudioPermission) return VoiceServiceStartDecision.DEFER_MISSING_MIC_PERMISSION
        if (isServiceAlreadyRunning) return VoiceServiceStartDecision.SKIP_ALREADY_RUNNING
        return VoiceServiceStartDecision.START_ALLOWED
    }
}
