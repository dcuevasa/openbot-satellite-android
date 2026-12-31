package ai.openbot.satellite.feature.voice

import ai.openbot.satellite.core.contracts.BundledWakeWord
import ai.openbot.satellite.core.contracts.VadEngine
import ai.openbot.satellite.core.contracts.WakeWordEngine
import ai.openbot.satellite.core.contracts.WakeWordPolicy
import android.content.res.AssetManager

/**
 * `:core:contracts.VadEngine` backed by `microWakeWord` v2 `vad.tflite` (LiteRT INT8).
 *
 * When driven inside [SingleOwnerAudioPipeline], [feedFeatureFrame] shares the
 * exact `MicroFrontend` spectrogram frames produced for wake-word detection so
 * feature extraction executes only once per 10 ms hop.
 */
class MicroVadEngine(
    private val assets: AssetManager? = null,
    private val scorerFactory: ((MicroWakeWordManifest) -> StreamingFeatureScorer)? = null,
    private val frontendFactory: ((Int) -> AudioFeatureFrontend)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : VadEngine {

    override val engineId: String = WakeWordPolicy.SPEECH_GATE_VAD_MODEL_ID

    private var manifest: MicroWakeWordManifest? = null
    private var scorer: StreamingFeatureScorer? = null
    private var standaloneFrontend: AudioFeatureFrontend? = null
    private var speechGate: VadSpeechGate = VadSpeechGate()
    private val scratchFeatures = FloatArray(NativeMicroFrontend.FEATURE_SIZE * MAX_SCRATCH_FRAMES)

    @Volatile
    var isInitialized: Boolean = false
        private set

    fun initialize() {
        if (isInitialized) return
        val assetMgr = assets
        val loadedManifest = if (assetMgr != null) {
            LiteRtStreamingScorer.loadAssetManifest(assetMgr, WakeWordPolicy.SPEECH_GATE_VAD_ASSET_PATH)
        } else {
            MicroWakeWordManifest(
                type = "micro",
                wakeWord = "vad",
                modelFileName = "vad.tflite",
                version = 2,
                probabilityCutoff = 0.5f,
                featureStepSizeMs = 10,
                slidingWindowSize = 5,
                tensorArenaSize = 16_772
            )
        }
        val modelAssetPath = WakeWordPolicy.SPEECH_GATE_VAD_ASSET_PATH
            .substringBeforeLast('/') + "/" + loadedManifest.modelFileName

        val createdScorer = scorerFactory?.invoke(loadedManifest) ?: run {
            requireNotNull(assetMgr) { "AssetManager required when no scorerFactory is supplied." }
            val buf = LiteRtStreamingScorer.loadAssetModelBuffer(assetMgr, modelAssetPath)
            LiteRtStreamingScorer(loadedManifest.wakeWord, buf, numThreads = 1)
        }

        manifest = loadedManifest
        scorer = createdScorer
        speechGate = VadSpeechGate(
            windowSize = loadedManifest.slidingWindowSize,
            cutoff = loadedManifest.probabilityCutoff,
            hangoverSlices = VadSpeechGate.DEFAULT_HANGOVER_SLICES
        )
        isInitialized = true
    }

    fun feedFeatureFrame(features: FloatArray, frameOffset: Int, nowMs: Long = clockMs()): Boolean {
        val activeScorer = scorer ?: return false
        val prob = activeScorer.scoreFeatureFrame(features, frameOffset)
        return if (prob != null) {
            speechGate.pushProbability(prob, nowMs)
        } else {
            speechGate.isSpeechActiveNow
        }
    }

    fun isSpeechActiveFromLatestGate(): Boolean = speechGate.isSpeechActiveNow

    fun lastProbability(): Float = speechGate.lastProbability

    override fun isSpeechActive(samples: ShortArray, count: Int): Boolean {
        if (!isInitialized || count <= 0) return false
        val fe = standaloneFrontend ?: run {
            val step = manifest?.featureStepSizeMs ?: NativeMicroFrontend.DEFAULT_STEP_SIZE_MS
            (frontendFactory?.invoke(step) ?: NativeMicroFrontend(PcmPreRollRingBuffer.SAMPLE_RATE_HZ, step))
                .also { standaloneFrontend = it }
        }
        val frames = fe.processPcm16k(samples, 0, count, scratchFeatures, MAX_SCRATCH_FRAMES)
        val now = clockMs()
        for (f in 0 until frames) {
            feedFeatureFrame(scratchFeatures, f * NativeMicroFrontend.FEATURE_SIZE, now)
        }
        return speechGate.isSpeechActiveNow
    }

    override fun reset() {
        scorer?.reset()
        standaloneFrontend?.reset()
        speechGate.reset()
    }

    fun release() {
        isInitialized = false
        scorer?.close()
        scorer = null
        standaloneFrontend?.close()
        standaloneFrontend = null
        speechGate.reset()
    }

    companion object {
        private const val MAX_SCRATCH_FRAMES = 16
    }
}

/**
 * `:core:contracts.WakeWordEngine` backed by `microWakeWord` v2 (LiteRT INT8)
 * with paired `vad.tflite` speech gating.
 *
 * Strictly enforces [WakeWordPolicy] (only Apache-2.0 `okay_nabu` and `hey_jarvis`).
 */
class MicroWakeWordEngine(
    val bundledWakeWord: BundledWakeWord,
    private val assets: AssetManager? = null,
    private val vadEngine: MicroVadEngine? = null,
    private val scorerFactory: ((MicroWakeWordManifest) -> StreamingFeatureScorer)? = null,
    private val frontendFactory: ((Int) -> AudioFeatureFrontend)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val requireVadGate: Boolean = true
) : WakeWordEngine {

    override val engineId: String = "microwakeword_v2:${bundledWakeWord.modelId}"

    private var manifest: MicroWakeWordManifest? = null
    private var scorer: StreamingFeatureScorer? = null
    private var ownedFrontend: AudioFeatureFrontend? = null
    private var gate: SlidingWindowGate = SlidingWindowGate(5, 0.97f)
    private val scratchFeatures = FloatArray(NativeMicroFrontend.FEATURE_SIZE * MAX_SCRATCH_FRAMES)

    @Volatile
    var isInitialized: Boolean = false
        private set

    @Volatile
    var sensitivityCutoffOffset: Float = 0f
        private set

    @Volatile
    var isPlaybackDuckingActive: Boolean = false
        private set

    @Volatile
    var lastProbability: Float = 0f
        private set

    val featureStepSizeMs: Int
        get() = manifest?.featureStepSizeMs ?: NativeMicroFrontend.DEFAULT_STEP_SIZE_MS

    val effectiveCutoff: Float
        get() = gate.effectiveCutoff()

    override suspend fun initialize() {
        initializeSync()
    }

    fun initializeSync() {
        if (isInitialized) return
        val assetMgr = assets
        val loadedManifest = if (assetMgr != null) {
            LiteRtStreamingScorer.loadAssetManifest(assetMgr, bundledWakeWord.manifestAssetPath)
        } else {
            MicroWakeWordManifest(
                type = "micro",
                wakeWord = bundledWakeWord.displayPhrase,
                modelFileName = "${bundledWakeWord.modelId}.tflite",
                version = 2,
                probabilityCutoff = 0.97f,
                featureStepSizeMs = 10,
                slidingWindowSize = 5,
                tensorArenaSize = 26_080
            )
        }
        val modelAssetPath = bundledWakeWord.manifestAssetPath
            .substringBeforeLast('/') + "/" + loadedManifest.modelFileName

        val createdScorer = scorerFactory?.invoke(loadedManifest) ?: run {
            requireNotNull(assetMgr) { "AssetManager required when no scorerFactory is supplied." }
            val buf = LiteRtStreamingScorer.loadAssetModelBuffer(assetMgr, modelAssetPath)
            LiteRtStreamingScorer(loadedManifest.wakeWord, buf, numThreads = 1)
        }

        manifest = loadedManifest
        scorer = createdScorer
        gate = SlidingWindowGate(
            windowSize = loadedManifest.slidingWindowSize,
            baseCutoff = loadedManifest.probabilityCutoff
        )
        applyCutoffOffsets()
        isInitialized = true
    }

    fun setSensitivityCutoffOffset(delta: Float) {
        sensitivityCutoffOffset = delta.coerceIn(-0.08f, 0.025f)
        applyCutoffOffsets()
    }

    fun setPlaybackDuckingActive(active: Boolean) {
        isPlaybackDuckingActive = active
        applyCutoffOffsets()
    }

    private fun applyCutoffOffsets() {
        val duckBonus = if (isPlaybackDuckingActive) PLAYBACK_DUCKING_CUTOFF_BONUS else 0f
        gate.cutoffOffset = sensitivityCutoffOffset + duckBonus
    }

    /**
     * Feeds a single pre-extracted 40-bin spectrogram frame into the wake scorer.
     * When [vadSpeechGateOpen] is `false` and [requireVadGate] is `true`, the
     * wake model still updates its streaming tensors cleanly but detection stays gated.
     */
    fun feedFeatureFrame(
        features: FloatArray,
        frameOffset: Int,
        vadSpeechGateOpen: Boolean,
        nowMs: Long = clockMs()
    ): String? {
        if (!isInitialized) return null
        val activeScorer = scorer ?: return null
        val prob = activeScorer.scoreFeatureFrame(features, frameOffset) ?: return null
        lastProbability = prob
        val triggered = gate.pushProbability(prob, nowMs)
        if (!triggered) return null
        if (requireVadGate && !vadSpeechGateOpen) {
            return null
        }
        return bundledWakeWord.displayPhrase
    }

    override fun feedPcm16k(samples: ShortArray, count: Int): String? {
        if (!isInitialized || count <= 0) return null
        val fe = ownedFrontend ?: run {
            val step = featureStepSizeMs
            (frontendFactory?.invoke(step) ?: NativeMicroFrontend(PcmPreRollRingBuffer.SAMPLE_RATE_HZ, step))
                .also { ownedFrontend = it }
        }
        val frames = fe.processPcm16k(samples, 0, count, scratchFeatures, MAX_SCRATCH_FRAMES)
        val now = clockMs()
        for (f in 0 until frames) {
            val off = f * NativeMicroFrontend.FEATURE_SIZE
            val vadOpen = if (vadEngine != null && vadEngine.isInitialized) {
                vadEngine.feedFeatureFrame(scratchFeatures, off, now)
            } else {
                true
            }
            val detected = feedFeatureFrame(scratchFeatures, off, vadOpen, now)
            if (detected != null) {
                return detected
            }
        }
        return null
    }

    fun resetState() {
        scorer?.reset()
        ownedFrontend?.reset()
        gate.reset(armCoolOff = true)
        lastProbability = 0f
    }

    override suspend fun release() {
        releaseSync()
    }

    fun releaseSync() {
        isInitialized = false
        scorer?.close()
        scorer = null
        ownedFrontend?.close()
        ownedFrontend = null
        gate.reset(armCoolOff = true)
        lastProbability = 0f
    }

    companion object {
        private const val MAX_SCRATCH_FRAMES = 16
        const val PLAYBACK_DUCKING_CUTOFF_BONUS: Float = 0.02f
    }
}
