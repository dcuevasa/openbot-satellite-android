package ai.openbot.satellite.feature.kiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdminEscapeHatchTest {

    @Test
    fun tapSequenceDetectorTriggersOnlyWithinWindow() {
        val detector = TapSequenceDetector(requiredTaps = 5, windowMs = 2_500L)
        assertFalse(detector.registerTap(0L))
        assertFalse(detector.registerTap(500L))
        assertFalse(detector.registerTap(1_000L))
        assertFalse(detector.registerTap(1_500L))
        assertTrue(detector.registerTap(2_000L))

        // Buffer clears after triggering
        assertFalse(detector.registerTap(2_100L))

        // Spread taps expire old entries
        detector.reset()
        assertFalse(detector.registerTap(0L))
        assertFalse(detector.registerTap(3_000L))
        assertFalse(detector.registerTap(3_500L))
        assertFalse(detector.registerTap(4_000L))
        assertFalse(detector.registerTap(4_500L))
        assertTrue(detector.registerTap(5_000L))
    }

    @Test
    fun adminPinCodecValidatesAndVerifiesSaltedHash() {
        assertTrue(AdminPinCodec.isValidPinFormat("1234"))
        assertTrue(AdminPinCodec.isValidPinFormat("98765432"))
        assertFalse(AdminPinCodec.isValidPinFormat("123"))
        assertFalse(AdminPinCodec.isValidPinFormat("123456789"))
        assertFalse(AdminPinCodec.isValidPinFormat("12a4"))

        val salt = AdminPinCodec.generateSaltHex()
        val hash = AdminPinCodec.hashPinHex("2468", salt)
        assertTrue(AdminPinCodec.verifyPin("2468", salt, hash))
        assertFalse(AdminPinCodec.verifyPin("2469", salt, hash))
        assertFalse(AdminPinCodec.verifyPin("2468", "other-salt", hash))
    }

    @Test
    fun adminPinGuardSupportsSetupModeAndLockoutCooldown() {
        val guard = AdminPinGuard(maxFailedAttempts = 3, cooldownMs = 30_000L)
        assertEquals(
            PinVerifyResult.AllowedSetupMode,
            guard.verify("", null, null, nowElapsedMs = 0L)
        )

        val salt = AdminPinCodec.generateSaltHex()
        val hash = AdminPinCodec.hashPinHex("1357", salt)

        assertEquals(
            PinVerifyResult.InvalidPin(remainingAttempts = 2),
            guard.verify("0000", salt, hash, nowElapsedMs = 1_000L)
        )
        assertEquals(
            PinVerifyResult.InvalidPin(remainingAttempts = 1),
            guard.verify("0000", salt, hash, nowElapsedMs = 2_000L)
        )
        assertEquals(
            PinVerifyResult.LockedOut(remainingCooldownMs = 30_000L),
            guard.verify("0000", salt, hash, nowElapsedMs = 3_000L)
        )
        assertEquals(
            PinVerifyResult.LockedOut(remainingCooldownMs = 20_000L),
            guard.verify("1357", salt, hash, nowElapsedMs = 13_000L)
        )
        assertEquals(
            PinVerifyResult.Verified,
            guard.verify("1357", salt, hash, nowElapsedMs = 34_000L)
        )
    }
}
