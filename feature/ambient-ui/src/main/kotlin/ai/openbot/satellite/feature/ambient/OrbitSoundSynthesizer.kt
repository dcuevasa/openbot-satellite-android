package ai.openbot.satellite.feature.ambient

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure-Kotlin procedural WAV synthesizer generating zero-asset, Apache-2.0 clean
 * 44.1 kHz 16-bit mono PCM earcons for [OrbitSoundTheme] × [OrbitSoundCue].
 *
 * Uses continuous phase integration so transient pitch envelopes never click,
 * normalizes peak output conservatively (`~0.44` FS / `-7.1 dBFS`), and forces
 * smooth boundary tapers (`samples.first() == 0 && samples.last() == 0`).
 */
object OrbitSoundSynthesizer {
    const val SAMPLE_RATE_HZ: Int = 44_100
    private const val TARGET_PEAK_NORMALIZED: Double = 0.44
    private const val BOUNDARY_FADE_SEC: Double = 0.004

    data class HarmonicPartial(
        val ratio: Double,
        val amplitude: Double,
        val decayScale: Double,
        val detuneRatio: Double = 1.0
    )

    data class SynthNote(
        val startSec: Double,
        val durationSec: Double,
        val freqHz: Double,
        val amplitude: Double = 1.0,
        val attackSec: Double = 0.005,
        val decayTauSec: Double = 0.065,
        val transientPitchDrop: Double = 0.0,
        val transientDecaySec: Double = 0.008
    )

    private data class ThemeProfile(
        val pitchScale: Double,
        val attackScale: Double,
        val transientDropScale: Double,
        val decayScale: Double,
        val partials: List<HarmonicPartial>
    )

    private fun profileFor(theme: OrbitSoundTheme): ThemeProfile = when (theme) {
        OrbitSoundTheme.KENNEY_INTERFACE,
        OrbitSoundTheme.ORBIT_GLASS -> ThemeProfile(
            pitchScale = 1.00,
            attackScale = 1.00,
            transientDropScale = 1.00,
            decayScale = 1.00,
            partials = listOf(
                HarmonicPartial(1.0, 1.00, 1.00, 1.000),
                HarmonicPartial(2.0, 0.34, 0.52, 1.003),
                HarmonicPartial(3.01, 0.14, 0.25, 0.997)
            )
        )
        OrbitSoundTheme.VELVET_PULSE -> ThemeProfile(
            pitchScale = 0.84,
            attackScale = 1.40,
            transientDropScale = 0.35,
            decayScale = 0.92,
            partials = listOf(
                HarmonicPartial(1.0, 1.00, 1.00, 1.000),
                HarmonicPartial(0.5, 0.22, 0.85, 1.000),
                HarmonicPartial(2.0, 0.12, 0.38, 1.000)
            )
        )
        OrbitSoundTheme.CRYSTAL_SYNTH -> ThemeProfile(
            pitchScale = 1.06,
            attackScale = 0.92,
            transientDropScale = 0.80,
            decayScale = 1.08,
            partials = listOf(
                HarmonicPartial(1.0, 1.00, 1.00, 1.000),
                HarmonicPartial(1.0035, 0.42, 0.92, 1.000),
                HarmonicPartial(2.0, 0.28, 0.60, 1.000),
                HarmonicPartial(4.0, 0.09, 0.28, 1.000)
            )
        )
    }

    private fun recipeFor(cue: OrbitSoundCue): Pair<Double, List<SynthNote>> = when (cue) {
        OrbitSoundCue.CAROUSEL_TICK -> 0.034 to listOf(
            SynthNote(0.0, 0.034, 520.0, amplitude = 1.0, attackSec = 0.0025, decayTauSec = 0.011, transientPitchDrop = 0.16, transientDecaySec = 0.006)
        )
        OrbitSoundCue.CAROUSEL_SETTLE -> 0.095 to listOf(
            SynthNote(0.0, 0.095, 392.0, amplitude = 0.85, attackSec = 0.007, decayTauSec = 0.034),
            SynthNote(0.008, 0.087, 587.3, amplitude = 0.55, attackSec = 0.007, decayTauSec = 0.032)
        )
        OrbitSoundCue.TAP_SOFT -> 0.042 to listOf(
            SynthNote(0.0, 0.042, 622.3, amplitude = 1.0, attackSec = 0.003, decayTauSec = 0.014, transientPitchDrop = 0.12, transientDecaySec = 0.007)
        )
        OrbitSoundCue.TOGGLE_ON -> 0.095 to listOf(
            SynthNote(0.0, 0.055, 587.3, amplitude = 0.85, attackSec = 0.004, decayTauSec = 0.028),
            SynthNote(0.030, 0.065, 880.0, amplitude = 1.0, attackSec = 0.004, decayTauSec = 0.032)
        )
        OrbitSoundCue.TOGGLE_OFF -> 0.095 to listOf(
            SynthNote(0.0, 0.055, 784.0, amplitude = 0.85, attackSec = 0.004, decayTauSec = 0.028),
            SynthNote(0.030, 0.065, 523.25, amplitude = 0.95, attackSec = 0.004, decayTauSec = 0.032)
        )
        OrbitSoundCue.DRAWER_OPEN -> 0.125 to listOf(
            SynthNote(0.0, 0.075, 523.25, amplitude = 0.80, attackSec = 0.006, decayTauSec = 0.038),
            SynthNote(0.034, 0.091, 784.0, amplitude = 0.95, attackSec = 0.006, decayTauSec = 0.044)
        )
        OrbitSoundCue.DRAWER_CLOSE -> 0.120 to listOf(
            SynthNote(0.0, 0.072, 659.25, amplitude = 0.82, attackSec = 0.006, decayTauSec = 0.036),
            SynthNote(0.034, 0.086, 440.0, amplitude = 0.90, attackSec = 0.006, decayTauSec = 0.040)
        )
        OrbitSoundCue.VOICE_WAKE -> 0.230 to listOf(
            SynthNote(0.0, 0.210, 523.25, amplitude = 0.86, attackSec = 0.006, decayTauSec = 0.075),
            SynthNote(0.038, 0.192, 783.99, amplitude = 0.82, attackSec = 0.006, decayTauSec = 0.075),
            SynthNote(0.076, 0.154, 1174.66, amplitude = 0.68, attackSec = 0.006, decayTauSec = 0.072)
        )
        OrbitSoundCue.VOICE_THINKING -> 0.145 to listOf(
            SynthNote(0.0, 0.090, 659.25, amplitude = 0.80, attackSec = 0.005, decayTauSec = 0.042),
            SynthNote(0.042, 0.103, 783.99, amplitude = 0.72, attackSec = 0.005, decayTauSec = 0.042)
        )
        OrbitSoundCue.VOICE_SPEAKING -> 0.175 to listOf(
            SynthNote(0.0, 0.150, 587.33, amplitude = 0.78, attackSec = 0.005, decayTauSec = 0.056),
            SynthNote(0.032, 0.143, 739.99, amplitude = 0.72, attackSec = 0.005, decayTauSec = 0.056),
            SynthNote(0.064, 0.111, 880.0, amplitude = 0.68, attackSec = 0.005, decayTauSec = 0.052)
        )
        OrbitSoundCue.VOICE_DISMISS -> 0.110 to listOf(
            SynthNote(0.0, 0.068, 587.33, amplitude = 0.80, attackSec = 0.005, decayTauSec = 0.032),
            SynthNote(0.032, 0.078, 392.0, amplitude = 0.85, attackSec = 0.005, decayTauSec = 0.036)
        )
        OrbitSoundCue.VOICE_ERROR -> 0.230 to listOf(
            SynthNote(0.0, 0.090, 329.63, amplitude = 0.90, attackSec = 0.005, decayTauSec = 0.040),
            SynthNote(0.095, 0.135, 261.63, amplitude = 0.95, attackSec = 0.005, decayTauSec = 0.052)
        )
        OrbitSoundCue.TIMER_COMPLETE -> 0.420 to listOf(
            SynthNote(0.0, 0.300, 523.25, amplitude = 0.84, attackSec = 0.005, decayTauSec = 0.095),
            SynthNote(0.105, 0.300, 783.99, amplitude = 0.86, attackSec = 0.005, decayTauSec = 0.095),
            SynthNote(0.210, 0.210, 1046.50, amplitude = 0.90, attackSec = 0.005, decayTauSec = 0.095)
        )
    }

    fun synthesizePcm16(theme: OrbitSoundTheme, cue: OrbitSoundCue): ShortArray {
        val profile = profileFor(theme)
        val (totalDurationSec, notes) = recipeFor(cue)
        val totalSamples = max(1, (totalDurationSec * SAMPLE_RATE_HZ).roundToInt())
        val buffer = DoubleArray(totalSamples)
        val noteFadeSamples = max(1, (BOUNDARY_FADE_SEC * SAMPLE_RATE_HZ).roundToInt())

        for (note in notes) {
            val startIdx = (note.startSec * SAMPLE_RATE_HZ).roundToInt().coerceIn(0, totalSamples - 1)
            val noteSamples = max(1, (note.durationSec * SAMPLE_RATE_HZ).roundToInt())
            val endIdx = min(totalSamples, startIdx + noteSamples)
            val activeLen = endIdx - startIdx
            val baseFreq = (note.freqHz * profile.pitchScale).coerceIn(140.0, 2200.0)
            val attackSec = (note.attackSec * profile.attackScale).coerceAtLeast(0.0015)
            val tauSec = (note.decayTauSec * profile.decayScale).coerceAtLeast(0.006)
            val transientDrop = note.transientPitchDrop * profile.transientDropScale
            val releaseStart = max(0, activeLen - noteFadeSamples)

            val phases = DoubleArray(profile.partials.size)
            for (localIdx in 0 until activeLen) {
                val t = localIdx.toDouble() / SAMPLE_RATE_HZ
                val attackEnv = if (t < attackSec) {
                    0.5 * (1.0 - cos(PI * t / attackSec))
                } else {
                    1.0
                }
                val releaseEnv = if (localIdx >= releaseStart && activeLen > releaseStart) {
                    val u = (localIdx - releaseStart).toDouble() / max(1, activeLen - 1 - releaseStart)
                    0.5 * (1.0 + cos(PI * u))
                } else {
                    1.0
                }
                val pitchMul = if (transientDrop > 0.0) {
                    1.0 + transientDrop * exp(-t / note.transientDecaySec)
                } else {
                    1.0
                }

                var sampleSum = 0.0
                for (pIdx in profile.partials.indices) {
                    val partial = profile.partials[pIdx]
                    val instFreq = baseFreq * partial.ratio * partial.detuneRatio * pitchMul
                    phases[pIdx] += (2.0 * PI * instFreq) / SAMPLE_RATE_HZ
                    val decayEnv = exp(-t / (tauSec * partial.decayScale))
                    sampleSum += sin(phases[pIdx]) * partial.amplitude * decayEnv
                }
                buffer[startIdx + localIdx] += sampleSum * note.amplitude * attackEnv * releaseEnv
            }
        }

        // Apply global raised-cosine boundary tapers so clips never click on start or end.
        val tailFadeSamples = min(totalSamples / 2, noteFadeSamples)
        for (i in 0 until tailFadeSamples) {
            val fadeIn = 0.5 * (1.0 - cos(PI * i / max(1, tailFadeSamples)))
            buffer[i] *= fadeIn
            val endPos = totalSamples - 1 - i
            buffer[endPos] *= fadeIn
        }

        var peak = 0.0
        for (v in buffer) {
            val a = abs(v)
            if (a > peak) peak = a
        }
        val scale = if (peak > 1e-9) (TARGET_PEAK_NORMALIZED * Short.MAX_VALUE) / peak else 0.0
        val pcm = ShortArray(totalSamples)
        for (i in 0 until totalSamples) {
            pcm[i] = (buffer[i] * scale).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        pcm[0] = 0
        pcm[pcm.lastIndex] = 0
        return pcm
    }

    fun synthesizeWav(theme: OrbitSoundTheme, cue: OrbitSoundCue): ByteArray =
        encodeWav(synthesizePcm16(theme, cue), SAMPLE_RATE_HZ)

    fun encodeWav(samples: ShortArray, sampleRateHz: Int = SAMPLE_RATE_HZ): ByteArray {
        val dataBytes = samples.size * 2
        val wav = ByteArray(44 + dataBytes)
        val byteRate = sampleRateHz * 2 // mono, 16-bit

        // RIFF header
        wav[0] = 'R'.code.toByte()
        wav[1] = 'I'.code.toByte()
        wav[2] = 'F'.code.toByte()
        wav[3] = 'F'.code.toByte()
        writeIntLE(wav, 4, 36 + dataBytes)
        wav[8] = 'W'.code.toByte()
        wav[9] = 'A'.code.toByte()
        wav[10] = 'V'.code.toByte()
        wav[11] = 'E'.code.toByte()

        // fmt chunk (PCM 16-bit mono)
        wav[12] = 'f'.code.toByte()
        wav[13] = 'm'.code.toByte()
        wav[14] = 't'.code.toByte()
        wav[15] = ' '.code.toByte()
        writeIntLE(wav, 16, 16)
        writeShortLE(wav, 20, 1) // PCM format
        writeShortLE(wav, 22, 1) // mono channels
        writeIntLE(wav, 24, sampleRateHz)
        writeIntLE(wav, 28, byteRate)
        writeShortLE(wav, 32, 2) // block align
        writeShortLE(wav, 34, 16) // bits per sample

        // data chunk
        wav[36] = 'd'.code.toByte()
        wav[37] = 'a'.code.toByte()
        wav[38] = 't'.code.toByte()
        wav[39] = 'a'.code.toByte()
        writeIntLE(wav, 40, dataBytes)

        var offset = 44
        for (s in samples) {
            writeShortLE(wav, offset, s.toInt())
            offset += 2
        }
        return wav
    }

    private fun writeIntLE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun writeShortLE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }
}
