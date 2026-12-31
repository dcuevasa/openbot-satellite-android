package ai.openbot.satellite.feature.openbot

import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Pure-Kotlin capped exponential backoff scheduler with bounded jitter for
 * resilient OpenBot Gateway WebSocket reconnects.
 */
class ExponentialBackoffPolicy(
    val baseDelayMs: Long = 1_000L,
    val maxDelayMs: Long = 60_000L,
    val multiplier: Double = 2.0,
    val jitterRatio: Double = 0.15,
    private val randomSource: () -> Double = { Math.random() }
) {
    private var attempt: Int = 0

    init {
        require(baseDelayMs > 0L) { "baseDelayMs must be positive." }
        require(maxDelayMs >= baseDelayMs) { "maxDelayMs must be >= baseDelayMs." }
        require(multiplier >= 1.0) { "multiplier must be >= 1.0." }
        require(jitterRatio in 0.0..0.5) { "jitterRatio must be in 0.0..0.5." }
    }

    fun currentAttempt(): Int = attempt

    fun nextDelayMs(): Long {
        val raw = baseDelayMs.toDouble() * multiplier.pow(attempt.toDouble())
        val capped = min(raw, maxDelayMs.toDouble())
        attempt++
        if (jitterRatio <= 0.0) {
            return capped.roundToLong().coerceIn(baseDelayMs, maxDelayMs)
        }
        val centered = (randomSource().coerceIn(0.0, 1.0) * 2.0) - 1.0
        val jittered = capped * (1.0 + centered * jitterRatio)
        return jittered.roundToLong().coerceIn(1L, maxDelayMs)
    }

    fun reset() {
        attempt = 0
    }
}
