package ai.openbot.satellite.feature.kiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockTaskPolicyTest {

    @Test
    fun defaultFlagsAllowOnlyGlobalActions() {
        val flags = LockTaskFeaturePolicy.buildFlags()
        assertEquals(LockTaskFeatureFlags.FEATURE_GLOBAL_ACTIONS, flags)
    }

    @Test
    fun notificationsAndOverviewForceHomeFlagForAospInvariant() {
        val withNotifications = LockTaskFeaturePolicy.buildFlags(allowNotifications = true)
        assertTrue((withNotifications and LockTaskFeatureFlags.FEATURE_HOME) != 0)

        val withOverview = LockTaskFeaturePolicy.sanitizeFlags(LockTaskFeatureFlags.FEATURE_OVERVIEW)
        assertTrue((withOverview and LockTaskFeatureFlags.FEATURE_HOME) != 0)
    }

    @Test
    fun decideEntryHandlesDeviceOwnerAndGracefulFallback() {
        assertEquals(
            LockTaskEntryAction.ENTER_DEVICE_OWNER_LOCK_TASK,
            LockTaskFeaturePolicy.decideEntry(
                isKioskArmed = true,
                isMaintenancePaused = false,
                isAlreadyInLockTask = false,
                isDeviceOwner = true,
                isLockTaskPermitted = true
            )
        )
        assertEquals(
            LockTaskEntryAction.USE_SOFT_KIOSK_FALLBACK,
            LockTaskFeaturePolicy.decideEntry(
                isKioskArmed = true,
                isMaintenancePaused = false,
                isAlreadyInLockTask = false,
                isDeviceOwner = false,
                isLockTaskPermitted = false,
                allowScreenPinningPrompt = false
            )
        )
        assertEquals(
            LockTaskEntryAction.ENTER_SCREEN_PINNING,
            LockTaskFeaturePolicy.decideEntry(
                isKioskArmed = true,
                isMaintenancePaused = false,
                isAlreadyInLockTask = false,
                isDeviceOwner = false,
                isLockTaskPermitted = false,
                allowScreenPinningPrompt = true
            )
        )
        assertEquals(
            LockTaskEntryAction.SKIP_MAINTENANCE_PAUSED,
            LockTaskFeaturePolicy.decideEntry(
                isKioskArmed = true,
                isMaintenancePaused = true,
                isAlreadyInLockTask = false,
                isDeviceOwner = true,
                isLockTaskPermitted = true
            )
        )
    }

    @Test
    fun crashLoopCircuitBreakerTripsOnThirdCrashWithinWindow() {
        val breaker = CrashLoopCircuitBreaker(maxCrashesInWindow = 3, windowMs = 60_000L)
        val first = breaker.recordCrashAndCheckShouldAutoRestart(emptyList(), 10_000L)
        assertTrue(first.allowAutoRestart)

        val second = breaker.recordCrashAndCheckShouldAutoRestart(first.updatedTimestampsMs, 25_000L)
        assertTrue(second.allowAutoRestart)

        val third = breaker.recordCrashAndCheckShouldAutoRestart(second.updatedTimestampsMs, 40_000L)
        assertFalse(third.allowAutoRestart)

        val afterWindow = breaker.recordCrashAndCheckShouldAutoRestart(third.updatedTimestampsMs, 120_000L)
        assertTrue(afterWindow.allowAutoRestart)
        assertEquals(1, afterWindow.updatedTimestampsMs.size)
    }
}
