package ai.openbot.satellite.feature.voice

import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Zero-allocation pre-roll circular PCM buffer (`16 kHz / 16-bit / mono`).
 *
 * Keeps the most recent [capacitySamples] samples so wake-word boundary audio
 * is preserved when transitioning from `IDLE` to `LISTENING`.
 */
class PcmPreRollRingBuffer(
    val capacitySamples: Int = DEFAULT_CAPACITY_SAMPLES
) {
    init {
        require(capacitySamples > 0) { "capacitySamples must be positive." }
    }

    private val storage = ShortArray(capacitySamples)
    private var writeIndex: Int = 0

    var availableSamples: Int = 0
        private set

    var totalSamplesWritten: Long = 0L
        private set

    fun write(src: ShortArray, offset: Int = 0, count: Int = src.size - offset) {
        require(offset >= 0 && count >= 0 && offset + count <= src.size) {
            "Invalid slice offset=$offset count=$count len=${src.size}"
        }
        if (count == 0) return

        totalSamplesWritten += count.toLong()

        if (count >= capacitySamples) {
            val tailOffset = offset + (count - capacitySamples)
            System.arraycopy(src, tailOffset, storage, 0, capacitySamples)
            writeIndex = 0
            availableSamples = capacitySamples
            return
        }

        val firstPart = minOf(count, capacitySamples - writeIndex)
        System.arraycopy(src, offset, storage, writeIndex, firstPart)
        val secondPart = count - firstPart
        if (secondPart > 0) {
            System.arraycopy(src, offset + firstPart, storage, 0, secondPart)
        }
        writeIndex = (writeIndex + count) % capacitySamples
        availableSamples = minOf(capacitySamples, availableSamples + count)
    }

    /**
     * Copies up to [maxSamples] of the most recent samples in chronological order
     * into `dest[0 until copied]` without allocating.
     */
    fun copyLatestInto(dest: ShortArray, maxSamples: Int = dest.size): Int {
        val requested = minOf(maxSamples, dest.size)
        if (requested <= 0 || availableSamples == 0) return 0
        val toCopy = minOf(availableSamples, requested)

        var start = writeIndex - toCopy
        if (start < 0) start += capacitySamples

        val firstPart = minOf(toCopy, capacitySamples - start)
        System.arraycopy(storage, start, dest, 0, firstPart)
        val secondPart = toCopy - firstPart
        if (secondPart > 0) {
            System.arraycopy(storage, 0, dest, firstPart, secondPart)
        }
        return toCopy
    }

    fun clear() {
        writeIndex = 0
        availableSamples = 0
        totalSamplesWritten = 0L
        storage.fill(0)
    }

    companion object {
        const val SAMPLE_RATE_HZ: Int = 16_000
        const val DEFAULT_PRE_ROLL_MS: Int = 500
        const val DEFAULT_CAPACITY_SAMPLES: Int = SAMPLE_RATE_HZ * DEFAULT_PRE_ROLL_MS / 1000 // 8,000
    }
}

/**
 * Zero-allocation RMS and envelope helpers mapped for room speech visualization.
 */
object AudioLevelMath {
    private const val NOISE_FLOOR_DBFS = -52.0
    private const val LOUD_SPEECH_DBFS = -14.0
    private const val LN10 = 2.302585092994046
    private const val MAX_SAMPLE_DOUBLE = 32768.0

    fun computeNormalizedRms(samples: ShortArray, offset: Int = 0, count: Int = samples.size - offset): Float {
        if (count <= 0 || offset < 0 || offset + count > samples.size) return 0f
        var sumSq = 0.0
        val end = offset + count
        for (i in offset until end) {
            val v = samples[i].toDouble() / MAX_SAMPLE_DOUBLE
            sumSq += v * v
        }
        val rms = sqrt(sumSq / count.toDouble())
        if (rms <= 1e-7) return 0f
        val dbfs = 20.0 * (ln(rms) / LN10)
        val norm = (dbfs - NOISE_FLOOR_DBFS) / (LOUD_SPEECH_DBFS - NOISE_FLOOR_DBFS)
        return norm.toFloat().coerceIn(0f, 1f)
    }

    fun smoothEnvelope(
        previous: Float,
        target: Float,
        attackAlpha: Float = 0.55f,
        releaseAlpha: Float = 0.22f
    ): Float {
        val clampedPrev = previous.coerceIn(0f, 1f)
        val clampedTarget = target.coerceIn(0f, 1f)
        val alpha = if (clampedTarget > clampedPrev) attackAlpha else releaseAlpha
        return (clampedPrev + (clampedTarget - clampedPrev) * alpha).coerceIn(0f, 1f)
    }
}
