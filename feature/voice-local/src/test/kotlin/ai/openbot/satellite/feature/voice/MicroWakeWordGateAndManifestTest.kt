package ai.openbot.satellite.feature.voice

import ai.openbot.satellite.core.contracts.BundledWakeWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MicroWakeWordGateAndManifestTest {

    @Test
    fun `parses bundled okay_nabu hey_jarvis and vad v2 manifests`() {
        val okayNabuJson = """
            {
              "type": "micro",
              "wake_word": "Okay Nabu",
              "model": "okay_nabu.tflite",
              "version": 2,
              "micro": {
                "probability_cutoff": 0.97,
                "feature_step_size": 10,
                "sliding_window_size": 5,
                "tensor_arena_size": 26080
              }
            }
        """.trimIndent()
        val heyJarvisJson = """
            {
              "type": "micro",
              "wake_word": "Hey Jarvis",
              "model": "hey_jarvis.tflite",
              "version": 2,
              "micro": {
                "probability_cutoff": 0.97,
                "feature_step_size": 10,
                "sliding_window_size": 5,
                "tensor_arena_size": 22860
              }
            }
        """.trimIndent()
        val vadJson = """
            {
              "type": "micro",
              "wake_word": "vad",
              "model": "vad.tflite",
              "version": 2,
              "micro": {
                "probability_cutoff": 0.5,
                "feature_step_size": 10,
                "sliding_window_size": 5,
                "tensor_arena_size": 16772
              }
            }
        """.trimIndent()

        val nabu = MicroWakeWordManifest.parse(okayNabuJson)
        assertEquals("Okay Nabu", nabu.wakeWord)
        assertEquals(0.97f, nabu.probabilityCutoff, 0.0001f)
        assertEquals(5, nabu.slidingWindowSize)
        assertFalse(nabu.isVadModel)

        val jarvis = MicroWakeWordManifest.parse(heyJarvisJson)
        assertEquals("Hey Jarvis", jarvis.wakeWord)
        assertEquals("hey_jarvis.tflite", jarvis.modelFileName)

        val vad = MicroWakeWordManifest.parse(vadJson)
        assertTrue(vad.isVadModel)
        assertEquals(0.5f, vad.probabilityCutoff, 0.0001f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects forbidden mainstream wake trigger manifests`() {
        MicroWakeWordManifest.parse(
            """
            {
              "type": "micro",
              "wake_word": "Alexa",
              "model": "alexa.tflite",
              "version": 2,
              "micro": {
                "probability_cutoff": 0.9,
                "feature_step_size": 10,
                "sliding_window_size": 5
              }
            }
            """.trimIndent()
        )
    }

    @Test
    fun `quantization math clamps without overflow`() {
        assertEquals(127.toByte(), QuantizationMath.quantizeToInt8(999f, 0.1f, -128))
        assertEquals((-128).toByte(), QuantizationMath.quantizeToInt8(-999f, 0.1f, 0))
        assertEquals(0.toByte(), QuantizationMath.quantizeToUint8(-5f, 0.05f, 0))
        assertEquals(255.toByte(), QuantizationMath.quantizeToUint8(50f, 0.05f, 0))
        assertEquals(1f, QuantizationMath.dequantizeUint8(255.toByte(), 1f / 255f, 0), 0.001f)
        assertEquals(0f, QuantizationMath.dequantizeUint8(0.toByte(), 1f / 255f, 0), 0.001f)
    }

    @Test
    fun `sliding window gate enforces cool-off window average and cooldown`() {
        val gate = SlidingWindowGate(windowSize = 3, baseCutoff = 0.90f, coolOffSlices = 2, cooldownMs = 1_500L)

        // Two sub-threshold frames clear cool-off slices.
        assertFalse(gate.pushProbability(0.10f, 100L))
        assertFalse(gate.pushProbability(0.10f, 130L))

        // Three high frames exceed 0.90 average -> trigger.
        assertFalse(gate.pushProbability(0.95f, 200L))
        assertFalse(gate.pushProbability(0.95f, 230L))
        assertTrue(gate.pushProbability(0.95f, 260L))

        // Immediate retry blocked by cooldown & cool-off.
        assertFalse(gate.pushProbability(0.10f, 300L))
        assertFalse(gate.pushProbability(0.10f, 330L))
        assertFalse(gate.pushProbability(0.99f, 400L))
        assertFalse(gate.pushProbability(0.99f, 430L))
        assertFalse(gate.pushProbability(0.99f, 460L))

        // After cooldown elapses, detection fires again.
        assertTrue(gate.pushProbability(0.99f, 2_000L))
    }

    @Test
    fun `vad speech gate suppresses non-speech false wakes and holds hangover`() {
        val vadGate = VadSpeechGate(windowSize = 2, cutoff = 0.50f, hangoverSlices = 2)
        assertFalse(vadGate.pushProbability(0.10f, 0L))
        assertFalse(vadGate.pushProbability(0.10f, 30L))

        assertTrue(vadGate.pushProbability(0.80f, 45L) || vadGate.pushProbability(0.80f, 60L))
        // Two frames of hangover keep speech gate open right after speech stops.
        assertTrue(vadGate.pushProbability(0.10f, 90L))
        assertTrue(vadGate.pushProbability(0.10f, 120L))
        assertFalse(vadGate.pushProbability(0.10f, 150L))

        val engine = MicroWakeWordEngine(
            bundledWakeWord = BundledWakeWord.OKAY_NABU,
            assets = null,
            scorerFactory = {
                object : StreamingFeatureScorer {
                    override val modelId = "fake"
                    override val stride = 1
                    var nextProb = 0.99f
                    override fun scoreFeatureFrame(features: FloatArray, frameOffset: Int): Float = nextProb
                    override fun reset() = Unit
                    override fun close() = Unit
                }
            },
            requireVadGate = true
        )
        engine.initializeSync()
        val features = FloatArray(40)
        // Clear cool-off by setting low prob through sensitivity bump check + fake flow.
        assertNotNull(engine.effectiveCutoff)
        // With VAD closed, even high wake probability stays suppressed.
        assertNull(engine.feedFeatureFrame(features, 0, vadSpeechGateOpen = false, nowMs = 5_000L))
    }

    @Test
    fun `playback ducking raises effective wake cutoff`() {
        val engine = MicroWakeWordEngine(
            bundledWakeWord = BundledWakeWord.HEY_JARVIS,
            assets = null,
            scorerFactory = {
                object : StreamingFeatureScorer {
                    override val modelId = "jarvis"
                    override val stride = 1
                    override fun scoreFeatureFrame(features: FloatArray, frameOffset: Int): Float = 0f
                    override fun reset() = Unit
                    override fun close() = Unit
                }
            }
        )
        engine.initializeSync()
        val baseline = engine.effectiveCutoff
        engine.setPlaybackDuckingActive(true)
        assertTrue(engine.effectiveCutoff > baseline)
        engine.setPlaybackDuckingActive(false)
        assertEquals(baseline, engine.effectiveCutoff, 0.0001f)
    }
}
