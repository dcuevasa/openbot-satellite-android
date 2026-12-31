package ai.openbot.satellite.feature.ambient

/**
 * Choreographer pacing helper enforcing per-tier frame budgets (`15`, `30`, `60 fps`)
 * on both 60 Hz and 120 Hz displays.
 */
object AnimationFramePacer {
    const val NANOS_PER_SECOND: Long = 1_000_000_000L
    private const val VSYNC_JITTER_FACTOR: Double = 0.90

    fun frameIntervalNs(targetFps: Int): Long {
        val clamped = targetFps.coerceIn(1, 120)
        return NANOS_PER_SECOND / clamped.toLong()
    }

    fun shouldRenderFrame(
        frameTimeNanos: Long,
        lastRenderedNanos: Long,
        targetFps: Int
    ): Boolean {
        if (lastRenderedNanos <= 0L) return true
        if (frameTimeNanos <= lastRenderedNanos) return false
        val elapsed = frameTimeNanos - lastRenderedNanos
        val minInterval = (frameIntervalNs(targetFps) * VSYNC_JITTER_FACTOR).toLong()
        return elapsed >= minInterval
    }

    fun computeMeasuredFps(
        frameTimestampsNanos: LongArray,
        sampleCount: Int
    ): Float {
        if (sampleCount < 2) return 0f
        val oldest = frameTimestampsNanos[0]
        val newest = frameTimestampsNanos[sampleCount - 1]
        val spanNs = newest - oldest
        if (spanNs <= 0L) return 0f
        return ((sampleCount - 1) * NANOS_PER_SECOND.toDouble() / spanNs.toDouble()).toFloat()
    }
}
