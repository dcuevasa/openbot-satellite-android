package ai.openbot.satellite.feature.voice

import ai.openbot.satellite.core.contracts.WakeWordPolicy
import java.io.Closeable
import kotlin.math.roundToInt

/**
 * Pure-Kotlin representation of an `esphome/micro-wake-word-models` v2 JSON manifest.
 */
data class MicroWakeWordManifest(
    val type: String,
    val wakeWord: String,
    val modelFileName: String,
    val version: Int,
    val probabilityCutoff: Float,
    val featureStepSizeMs: Int,
    val slidingWindowSize: Int,
    val tensorArenaSize: Int
) {
    val isVadModel: Boolean
        get() = wakeWord.equals("vad", ignoreCase = true)

    init {
        require(version == 2) { "Expected microWakeWord manifest v2, got v$version." }
        require(modelFileName.isNotBlank()) { "model file name cannot be blank." }
        require(probabilityCutoff in 0f..1f) { "probabilityCutoff must be within [0, 1]." }
        require(featureStepSizeMs > 0) { "featureStepSizeMs must be positive." }
        require(slidingWindowSize > 0) { "slidingWindowSize must be positive." }
        if (!isVadModel) {
            require(WakeWordPolicy.isAllowedBundledTrigger(wakeWord)) {
                "Wake word '$wakeWord' is excluded by WakeWordPolicy."
            }
        }
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun parse(rawJson: String): MicroWakeWordManifest {
            val root = MinimalJsonParser.parse(rawJson) as? Map<String, Any?>
                ?: error("Manifest root must be a JSON object.")
            val micro = root["micro"] as? Map<String, Any?>
                ?: error("Manifest missing 'micro' section.")

            val type = (root["type"] as? String) ?: "micro"
            val wakeWord = (root["wake_word"] as? String) ?: error("Manifest missing 'wake_word'.")
            val model = (root["model"] as? String) ?: error("Manifest missing 'model'.")
            val version = (root["version"] as? Number)?.toInt() ?: 0
            val cutoff = (micro["probability_cutoff"] as? Number)?.toFloat()
                ?: error("Manifest missing 'micro.probability_cutoff'.")
            val stepMs = (micro["feature_step_size"] as? Number)?.toInt() ?: 10
            val windowSize = (micro["sliding_window_size"] as? Number)?.toInt() ?: 5
            val arena = (micro["tensor_arena_size"] as? Number)?.toInt() ?: 0

            return MicroWakeWordManifest(
                type = type,
                wakeWord = wakeWord,
                modelFileName = model,
                version = version,
                probabilityCutoff = cutoff,
                featureStepSizeMs = stepMs,
                slidingWindowSize = windowSize,
                tensorArenaSize = arena
            )
        }
    }
}

/**
 * Quantization helpers matching TensorFlow Lite Micro INT8/UINT8 affine parameters.
 */
object QuantizationMath {
    fun quantizeToInt8(value: Float, scale: Float, zeroPoint: Int): Byte {
        require(scale > 0f) { "Quantization scale must be positive." }
        return ((value / scale) + zeroPoint).roundToInt().coerceIn(-128, 127).toByte()
    }

    fun quantizeToUint8(value: Float, scale: Float, zeroPoint: Int): Byte {
        require(scale > 0f) { "Quantization scale must be positive." }
        return ((value / scale) + zeroPoint).roundToInt().coerceIn(0, 255).toByte()
    }

    fun dequantizeUint8(raw: Byte, scale: Float, zeroPoint: Int): Float {
        return (((raw.toInt() and 0xFF) - zeroPoint) * scale).coerceIn(0f, 1f)
    }

    fun dequantizeInt8(raw: Byte, scale: Float, zeroPoint: Int): Float {
        return ((raw.toInt() - zeroPoint) * scale).coerceIn(0f, 1f)
    }
}

/**
 * Zero-allocation sliding-window probability gate with cool-off slices and timestamp cooldown.
 */
class SlidingWindowGate(
    val windowSize: Int,
    baseCutoff: Float,
    private val coolOffSlices: Int = DEFAULT_COOL_OFF_SLICES,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS
) {
    init {
        require(windowSize > 0) { "windowSize must be positive." }
        require(baseCutoff in 0f..1f) { "baseCutoff must be in [0, 1]." }
    }

    private val ring = FloatArray(windowSize)
    private var head: Int = 0
    private var count: Int = 0
    private var ignoreSlicesRemaining: Int = coolOffSlices
    private var lastTriggerMs: Long = Long.MIN_VALUE / 2

    @Volatile
    var baseCutoff: Float = baseCutoff.coerceIn(0f, 1f)

    @Volatile
    var cutoffOffset: Float = 0f

    @Volatile
    var lastProbability: Float = 0f
        private set

    @Volatile
    var lastWindowAverage: Float = 0f
        private set

    fun effectiveCutoff(): Float = (baseCutoff + cutoffOffset).coerceIn(0.05f, 0.995f)

    /**
     * Pushes one inference probability. Returns `true` when the sliding window average
     * exceeds [effectiveCutoff] after cool-off and cooldown have elapsed.
     */
    fun pushProbability(probability: Float, nowMs: Long): Boolean {
        val clamped = probability.coerceIn(0f, 1f)
        lastProbability = clamped

        ring[head] = clamped
        head = (head + 1) % windowSize
        if (count < windowSize) count++

        var sum = 0f
        for (i in 0 until count) {
            sum += ring[i]
        }
        val avg = sum / count.toFloat()
        lastWindowAverage = avg

        val cutoff = effectiveCutoff()
        if (ignoreSlicesRemaining > 0) {
            if (clamped < cutoff) {
                ignoreSlicesRemaining--
            }
            return false
        }

        if (count < windowSize) return false
        if (nowMs - lastTriggerMs < cooldownMs) return false

        if (avg > cutoff) {
            lastTriggerMs = nowMs
            resetWindow(armCoolOff = true)
            return true
        }
        return false
    }

    fun isAboveCutoff(probability: Float, nowMs: Long): Boolean {
        val clamped = probability.coerceIn(0f, 1f)
        lastProbability = clamped

        ring[head] = clamped
        head = (head + 1) % windowSize
        if (count < windowSize) count++

        var sum = 0f
        for (i in 0 until count) {
            sum += ring[i]
        }
        val avg = sum / count.toFloat()
        lastWindowAverage = avg
        return count >= windowSize && avg > effectiveCutoff() && nowMs >= 0L
    }

    fun reset(armCoolOff: Boolean = true) {
        resetWindow(armCoolOff = armCoolOff)
        lastProbability = 0f
        lastWindowAverage = 0f
    }

    private fun resetWindow(armCoolOff: Boolean) {
        ring.fill(0f)
        head = 0
        count = 0
        ignoreSlicesRemaining = if (armCoolOff) coolOffSlices else 0
    }

    companion object {
        const val DEFAULT_COOL_OFF_SLICES: Int = 5
        const val DEFAULT_COOLDOWN_MS: Long = 1_500L
    }
}

/**
 * Wraps the `vad.tflite` sliding window probability with a speech hangover counter
 * so speech active right before the final wake phoneme keeps the wake gate open.
 */
class VadSpeechGate(
    windowSize: Int = 5,
    cutoff: Float = 0.50f,
    private val hangoverSlices: Int = DEFAULT_HANGOVER_SLICES
) {
    private val gate = SlidingWindowGate(
        windowSize = windowSize,
        baseCutoff = cutoff,
        coolOffSlices = 0,
        cooldownMs = 0L
    )
    private var remainingHangover: Int = 0

    @Volatile
    var isSpeechActiveNow: Boolean = false
        private set

    val lastProbability: Float
        get() = gate.lastProbability

    val lastWindowAverage: Float
        get() = gate.lastWindowAverage

    fun pushProbability(probability: Float, nowMs: Long): Boolean {
        val active = gate.isAboveCutoff(probability, nowMs)
        if (active) {
            remainingHangover = hangoverSlices
            isSpeechActiveNow = true
        } else if (remainingHangover > 0) {
            remainingHangover--
            isSpeechActiveNow = true
        } else {
            isSpeechActiveNow = false
        }
        return isSpeechActiveNow
    }

    fun reset() {
        gate.reset(armCoolOff = false)
        remainingHangover = 0
        isSpeechActiveNow = false
    }

    companion object {
        // ~480 ms hangover at 30 ms per stride-3 VAD inference slice
        const val DEFAULT_HANGOVER_SLICES: Int = 16
    }
}

interface AudioFeatureFrontend : Closeable {
    val featureSize: Int
    fun processPcm16k(
        samples: ShortArray,
        offset: Int,
        count: Int,
        outFeatures: FloatArray,
        maxFrames: Int
    ): Int

    fun reset()
}

interface StreamingFeatureScorer : Closeable {
    val modelId: String
    val stride: Int
    fun scoreFeatureFrame(features: FloatArray, frameOffset: Int): Float?
    fun reset()
}

/**
 * Dependency-free JSON parser for `microWakeWord` v2 manifests (JVM unit-test safe).
 */
internal object MinimalJsonParser {
    fun parse(raw: String): Any? {
        val p = Parser(raw)
        val v = p.readValue()
        p.skipWs()
        require(p.eof()) { "Trailing characters in JSON." }
        return v
    }

    private class Parser(private val s: String) {
        private var i = 0
        fun eof(): Boolean = i >= s.length
        fun skipWs() { while (i < s.length && s[i].isWhitespace()) i++ }

        fun readValue(): Any? {
            skipWs()
            if (eof()) error("Unexpected EOF")
            return when (s[i]) {
                '{' -> readObj()
                '[' -> readArr()
                '"' -> readStr()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                else -> readNum()
            }
        }

        private fun expect(tok: String) {
            require(s.startsWith(tok, i)) { "Expected $tok at $i" }
            i += tok.length
        }

        private fun readObj(): Map<String, Any?> {
            i++
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (!eof() && s[i] == '}') { i++; return map }
            while (true) {
                skipWs()
                val k = readStr()
                skipWs()
                require(!eof() && s[i] == ':') { "Expected ':'" }
                i++
                map[k] = readValue()
                skipWs()
                when (s[i]) {
                    ',' -> i++
                    '}' -> { i++; return map }
                    else -> error("Expected ',' or '}'")
                }
            }
        }

        private fun readArr(): List<Any?> {
            i++
            val list = ArrayList<Any?>()
            skipWs()
            if (!eof() && s[i] == ']') { i++; return list }
            while (true) {
                list.add(readValue())
                skipWs()
                when (s[i]) {
                    ',' -> i++
                    ']' -> { i++; return list }
                    else -> error("Expected ',' or ']'")
                }
            }
        }

        private fun readStr(): String {
            require(!eof() && s[i] == '"') { "Expected '\"'" }
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    val esc = s[i++]
                    when (esc) {
                        '"', '\\', '/' -> sb.append(esc)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            sb.append(s.substring(i, i + 4).toInt(16).toChar())
                            i += 4
                        }
                        else -> error("Bad escape \\$esc")
                    }
                } else {
                    sb.append(c)
                }
            }
            error("Unterminated string")
        }

        private fun readNum(): Number {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && s[i].isDigit()) i++
            var isFloat = false
            if (i < s.length && s[i] == '.') {
                isFloat = true
                i++
                while (i < s.length && s[i].isDigit()) i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                isFloat = true
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                while (i < s.length && s[i].isDigit()) i++
            }
            val tok = s.substring(start, i)
            return if (isFloat) tok.toDouble() else tok.toLong()
        }
    }
}
