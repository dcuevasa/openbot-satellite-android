package ai.openbot.satellite.feature.kiosk

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceServiceStartPolicyTest {

    @Test
    fun blocksBackgroundBootAndPackageReplacedBroadcasts() {
        assertEquals(
            VoiceServiceStartDecision.BLOCKED_BACKGROUND_TRIGGER,
            VoiceServiceStartPolicy.evaluate(
                trigger = VoiceServiceStartTrigger.BOOT_COMPLETED_BROADCAST,
                isActivityResumedAndVisible = false,
                hasRecordAudioPermission = true,
                isServiceAlreadyRunning = false,
                isMaintenancePaused = false
            )
        )
        assertEquals(
            VoiceServiceStartDecision.BLOCKED_BACKGROUND_TRIGGER,
            VoiceServiceStartPolicy.evaluate(
                trigger = VoiceServiceStartTrigger.PACKAGE_REPLACED_BROADCAST,
                isActivityResumedAndVisible = true,
                hasRecordAudioPermission = true,
                isServiceAlreadyRunning = false,
                isMaintenancePaused = false
            )
        )
    }

    @Test
    fun allowsForegroundStartOnlyWhenVisiblePermittedActiveAndNotRunning() {
        assertEquals(
            VoiceServiceStartDecision.START_ALLOWED,
            VoiceServiceStartPolicy.evaluate(
                trigger = VoiceServiceStartTrigger.ACTIVITY_ON_RESUME,
                isActivityResumedAndVisible = true,
                hasRecordAudioPermission = true,
                isServiceAlreadyRunning = false,
                isMaintenancePaused = false
            )
        )
        assertEquals(
            VoiceServiceStartDecision.DEFER_ACTIVITY_NOT_VISIBLE,
            VoiceServiceStartPolicy.evaluate(
                trigger = VoiceServiceStartTrigger.PERMISSION_GRANTED_CALLBACK,
                isActivityResumedAndVisible = false,
                hasRecordAudioPermission = true,
                isServiceAlreadyRunning = false,
                isMaintenancePaused = false
            )
        )
        assertEquals(
            VoiceServiceStartDecision.DEFER_MISSING_MIC_PERMISSION,
            VoiceServiceStartPolicy.evaluate(
                trigger = VoiceServiceStartTrigger.ACTIVITY_ON_RESUME,
                isActivityResumedAndVisible = true,
                hasRecordAudioPermission = false,
                isServiceAlreadyRunning = false,
                isMaintenancePaused = false
            )
        )
        assertEquals(
            VoiceServiceStartDecision.SKIP_ALREADY_RUNNING,
            VoiceServiceStartPolicy.evaluate(
                trigger = VoiceServiceStartTrigger.ACTIVITY_ON_RESUME,
                isActivityResumedAndVisible = true,
                hasRecordAudioPermission = true,
                isServiceAlreadyRunning = true,
                isMaintenancePaused = false
            )
        )
        assertEquals(
            VoiceServiceStartDecision.SKIP_MAINTENANCE_PAUSED,
            VoiceServiceStartPolicy.evaluate(
                trigger = VoiceServiceStartTrigger.ACTIVITY_ON_RESUME,
                isActivityResumedAndVisible = true,
                hasRecordAudioPermission = true,
                isServiceAlreadyRunning = false,
                isMaintenancePaused = true
            )
        )
    }
}
