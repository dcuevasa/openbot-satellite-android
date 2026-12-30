package ai.openbot.satellite.feature.kiosk

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Detects a rapid sequence of taps (default: 5 taps within 2.5 seconds) on a hidden
 * hotspot or title surface to open the admin escape hatch.
 */
class TapSequenceDetector(
    private val requiredTaps: Int = 5,
    private val windowMs: Long = 2_500L
) {
    init {
        require(requiredTaps >= 2) { "requiredTaps must be at least 2." }
        require(windowMs > 0L) { "windowMs must be positive." }
    }

    private val tapTimestamps = ArrayDeque<Long>()

    fun registerTap(nowElapsedMs: Long): Boolean {
        val cutoff = nowElapsedMs - windowMs
        while (tapTimestamps.isNotEmpty() && tapTimestamps.first() < cutoff) {
            tapTimestamps.removeFirst()
        }
        tapTimestamps.addLast(nowElapsedMs)
        if (tapTimestamps.size >= requiredTaps) {
            tapTimestamps.clear()
            return true
        }
        return false
    }

    fun reset() {
        tapTimestamps.clear()
    }
}

/**
 * Salted SHA-256 codec for the local 4–8 digit kiosk admin PIN.
 * Verification uses constant-time comparison to avoid timing side channels.
 */
object AdminPinCodec {
    private const val SALT_BYTES = 16
    private val secureRandom = SecureRandom()

    fun isValidPinFormat(pin: String): Boolean =
        pin.length in 4..8 && pin.all { it in '0'..'9' }

    fun generateSaltHex(): String {
        val bytes = ByteArray(SALT_BYTES)
        secureRandom.nextBytes(bytes)
        return bytes.toHex()
    }

    fun hashPinHex(pin: String, saltHex: String): String {
        require(isValidPinFormat(pin)) { "Admin PIN must be 4 to 8 digits." }
        require(saltHex.isNotBlank()) { "saltHex cannot be blank." }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$saltHex:$pin".encodeToByteArray())
        return digest.toHex()
    }

    fun verifyPin(candidatePin: String, saltHex: String, expectedHashHex: String): Boolean {
        if (!isValidPinFormat(candidatePin)) return false
        if (saltHex.isBlank() || expectedHashHex.isBlank()) return false
        val actual = hashPinHex(candidatePin, saltHex).encodeToByteArray()
        val expected = expectedHashHex.lowercase().encodeToByteArray()
        return MessageDigest.isEqual(actual, expected)
    }

    private fun ByteArray.toHex(): String {
        val hexChars = CharArray(size * 2)
        val alphabet = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            hexChars[i * 2] = alphabet[v ushr 4]
            hexChars[i * 2 + 1] = alphabet[v and 0x0F]
        }
        return String(hexChars)
    }
}

sealed interface PinVerifyResult {
    data object AllowedSetupMode : PinVerifyResult
    data object Verified : PinVerifyResult
    data class InvalidPin(val remainingAttempts: Int) : PinVerifyResult
    data class LockedOut(val remainingCooldownMs: Long) : PinVerifyResult
}

/**
 * Rate-limits admin PIN attempts with a temporary cooldown window.
 */
class AdminPinGuard(
    private val maxFailedAttempts: Int = 5,
    private val cooldownMs: Long = 30_000L
) {
    init {
        require(maxFailedAttempts > 0) { "maxFailedAttempts must be positive." }
        require(cooldownMs > 0L) { "cooldownMs must be positive." }
    }

    private var failedAttempts: Int = 0
    private var cooldownUntilElapsedMs: Long = 0L

    fun verify(
        candidatePin: String,
        saltHex: String?,
        expectedHashHex: String?,
        nowElapsedMs: Long
    ): PinVerifyResult {
        if (saltHex.isNullOrBlank() || expectedHashHex.isNullOrBlank()) {
            reset()
            return PinVerifyResult.AllowedSetupMode
        }
        if (nowElapsedMs < cooldownUntilElapsedMs) {
            return PinVerifyResult.LockedOut(cooldownUntilElapsedMs - nowElapsedMs)
        }
        if (AdminPinCodec.verifyPin(candidatePin, saltHex, expectedHashHex)) {
            reset()
            return PinVerifyResult.Verified
        }
        failedAttempts += 1
        if (failedAttempts >= maxFailedAttempts) {
            failedAttempts = 0
            cooldownUntilElapsedMs = nowElapsedMs + cooldownMs
            return PinVerifyResult.LockedOut(cooldownMs)
        }
        return PinVerifyResult.InvalidPin(remainingAttempts = maxFailedAttempts - failedAttempts)
    }

    fun reset() {
        failedAttempts = 0
        cooldownUntilElapsedMs = 0L
    }
}
