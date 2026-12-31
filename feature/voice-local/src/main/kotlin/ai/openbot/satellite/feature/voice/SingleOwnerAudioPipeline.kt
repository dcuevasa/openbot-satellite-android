package ai.openbot.satellite.feature.voice

import ai.openbot.satellite.core.contracts.AssistantSessionState
import ai.openbot.satellite.core.contracts.BundledWakeWord
import ai.openbot.satellite.core.contracts.WakeWordPolicy
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ConcurrentLinkedQueue

data class AudioPipelineSnapshot(
    val isRunning: Boolean = false,
    val isAudioRecordActive: Boolean = false,
    val isMicMuted: Boolean = false,
    val activeWakeWord: BundledWakeWord = WakeWordPolicy.DEFAULT_WAKE_WORD,
    val isEngineLoaded: Boolean = false,
    val isVadLoaded: Boolean = false,
    val isAecActive: Boolean = false,
    val sessionState: AssistantSessionState = AssistantSessionState.IDLE,
    val wakeDetectionsCount: Long = 0L,
    val lastWakeProbability: Float = 0f,
    val lastError: String? = null
)

/**
 * Single-owner `AudioRecord` + `AcousticEchoCanceler` + `NativeMicroFrontend` +
 * `microWakeWord` v2 (`okay_nabu` / `hey_jarvis`) + `vad.tflite` capture pipeline.
 *
 * All audio reads, DSP feature extraction, LiteRT inference, phrase hot-reloads,
 * and mute/unmute transitions execute strictly on one urgent-audio thread:
 * - Zero concurrent `AudioRecord` readers
 * - Zero per-chunk heap allocations in steady state
 * - True OS-level `AudioRecord.stop()` + `release()` when muted (`0%` DSP CPU while muted)
 */
class SingleOwnerAudioPipeline(
    context: Context,
    private val ttsProvider: AndroidTtsProvider,
    private val onStateChanged: (AssistantSessionState, String?) -> Unit,
    private val onLiveRmsChanged: (Float) -> Unit,
    private val onTurnCompleted: (LocalTurnOutcome) -> Unit,
    private val onSnapshotChanged: (AudioPipelineSnapshot) -> Unit
) {
    private val assets = context.applicationContext.assets
    private val wakeLock = Object()
    private val injectedPcmQueue = ConcurrentLinkedQueue<ShortArray>()

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var requestedMuted: Boolean = false

    @Volatile
    private var requestedWakeWord: BundledWakeWord = WakeWordPolicy.DEFAULT_WAKE_WORD

    @Volatile
    private var requestedSensitivityOffset: Float = 0f

    @Volatile
    private var pendingCancelTurn: Boolean = false

    @Volatile
    private var pendingSpeakTest: Pair<String, String>? = null

    @Volatile
    private var snapshot: AudioPipelineSnapshot = AudioPipelineSnapshot()

    private var workerThread: Thread? = null

    private var audioRecord: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var sharedFrontend: AudioFeatureFrontend? = null
    private var vadEngine: MicroVadEngine? = null
    private var wakeEngine: MicroWakeWordEngine? = null

    private val pcmReadBuffer = ShortArray(CHUNK_SAMPLES)
    private val featureScratch = FloatArray(NativeMicroFrontend.FEATURE_SIZE * MAX_FRAMES_PER_CHUNK)
    private val preRollBuffer = PcmPreRollRingBuffer(PcmPreRollRingBuffer.DEFAULT_CAPACITY_SAMPLES)

    private val coordinator = VoiceSessionCoordinator(
        preRollBuffer = preRollBuffer,
        listener = object : VoiceCoordinatorListener {
            override fun onSessionStateChanged(state: AssistantSessionState, displayText: String?) {
                wakeEngine?.setPlaybackDuckingActive(state == AssistantSessionState.SPEAKING || state == AssistantSessionState.ANNOUNCING)
                updateSnapshot { copy(sessionState = state) }
                onStateChanged(state, displayText)
            }

            override fun onLiveRmsChanged(rms: Float) {
                this@SingleOwnerAudioPipeline.onLiveRmsChanged.invoke(rms)
            }

            override fun onWakeDetected(phrase: String, probability: Float) {
                Log.i(TAG, "WAKE DETECTED phrase='$phrase' prob=${"%.3f".format(probability)}")
                updateSnapshot {
                    copy(
                        wakeDetectionsCount = wakeDetectionsCount + 1L,
                        lastWakeProbability = probability
                    )
                }
            }

            override fun onTurnCompleted(outcome: LocalTurnOutcome) {
                Log.i(TAG, "TURN COMPLETED source='${outcome.sourceLabel}' prompt='${outcome.promptSummary}'")
                this@SingleOwnerAudioPipeline.onTurnCompleted.invoke(outcome)
            }

            override fun onTtsSpeakRequested(text: String, onFinished: () -> Unit) {
                ttsProvider.speakAsync(text, onFinished)
            }

            override fun onTtsStopRequested() {
                ttsProvider.stop()
            }
        }
    )

    fun currentSnapshot(): AudioPipelineSnapshot = snapshot

    fun start(
        initialWakeWord: BundledWakeWord,
        initialMuted: Boolean,
        sensitivityOffset: Float
    ) {
        if (running) return
        requestedWakeWord = initialWakeWord
        requestedMuted = initialMuted
        requestedSensitivityOffset = sensitivityOffset
        running = true
        updateSnapshot {
            copy(
                isRunning = true,
                activeWakeWord = initialWakeWord,
                isMicMuted = initialMuted,
                lastError = null
            )
        }
        workerThread = Thread(::runLoop, "orbit-audio-pipeline").apply {
            isDaemon = true
            start()
        }
    }

    fun setWakeWord(next: BundledWakeWord) {
        requestedWakeWord = next
        synchronized(wakeLock) { wakeLock.notifyAll() }
    }

    fun setMuted(muted: Boolean) {
        requestedMuted = muted
        if (muted) {
            ttsProvider.stop()
        }
        synchronized(wakeLock) { wakeLock.notifyAll() }
    }

    fun setSensitivityOffset(offset: Float) {
        requestedSensitivityOffset = offset.coerceIn(-0.08f, 0.025f)
        wakeEngine?.setSensitivityCutoffOffset(requestedSensitivityOffset)
    }

    fun cancelActiveTurn() {
        pendingCancelTurn = true
        ttsProvider.stop()
        synchronized(wakeLock) { wakeLock.notifyAll() }
    }

    fun setTurnDelegate(delegate: VoiceTurnDelegate?) {
        coordinator.turnDelegate = delegate
    }

    fun setExternalSpeakerStopper(stopper: (() -> Unit)?) {
        coordinator.setExternalSpeakerStopper(stopper)
    }

    fun updateActiveTurnCaption(turnToken: Long, state: AssistantSessionState, caption: String) {
        coordinator.updateActiveTurnCaption(turnToken, state, caption)
    }

    fun speakDelegatedReply(
        turnToken: Long,
        outcome: LocalTurnOutcome,
        externalSpeaker: ((onDone: () -> Unit) -> Unit)? = null,
        listenForFollowUp: Boolean = false
    ) {
        coordinator.speakDelegatedReply(turnToken, outcome, externalSpeaker, listenForFollowUp)
    }

    fun presentProactiveAnnouncement(
        text: String,
        sourceLabel: String = "OpenBot Gateway",
        externalSpeaker: ((onDone: () -> Unit) -> Unit)? = null,
        listenForFollowUp: Boolean = false
    ) {
        coordinator.presentProactiveAnnouncement(text, sourceLabel, externalSpeaker, listenForFollowUp)
    }

    fun triggerLocalSpeakTest(replyText: String, promptSummary: String) {
        pendingSpeakTest = replyText to promptSummary
        synchronized(wakeLock) { wakeLock.notifyAll() }
    }

    /**
     * Feeds a 16 kHz mono 16-bit PCM array through the exact same live frontend,
     * wake model, VAD model, and coordinator loop (used for debug verification).
     */
    fun injectPcmForVerification(samples: ShortArray) {
        if (!running || samples.isEmpty()) return
        injectedPcmQueue.offer(samples)
        synchronized(wakeLock) { wakeLock.notifyAll() }
    }

    fun stop() {
        if (!running) return
        running = false
        ttsProvider.stop()
        synchronized(wakeLock) { wakeLock.notifyAll() }
        workerThread?.let { thread ->
            runCatching { thread.join(1_500L) }
        }
        workerThread = null
        releaseAllResources()
        updateSnapshot {
            copy(
                isRunning = false,
                isAudioRecordActive = false,
                isAecActive = false,
                isEngineLoaded = false,
                isVadLoaded = false,
                sessionState = AssistantSessionState.IDLE
            )
        }
    }

    private fun runLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }

        if (!ensureEnginesInitialized(requestedWakeWord)) {
            Log.e(TAG, "Audio pipeline engines failed to initialize.")
        }

        while (running) {
            if (pendingCancelTurn) {
                pendingCancelTurn = false
                coordinator.cancelActiveTurn(notifyIdle = true)
            }

            pendingSpeakTest?.let { (reply, prompt) ->
                pendingSpeakTest = null
                coordinator.triggerLocalSpeakTest(replyText = reply, promptSummary = prompt)
            }

            val desiredWake = requestedWakeWord
            if (desiredWake != coordinator.activeWakeWord || wakeEngine == null) {
                reloadWakeWord(desiredWake)
            }

            val desiredMuted = requestedMuted
            if (desiredMuted != coordinator.isMuted) {
                coordinator.setMuted(desiredMuted)
                if (desiredMuted) {
                    stopAndReleaseAudioRecord()
                    Log.i(TAG, "Mic muted: AudioRecord stopped and released.")
                } else {
                    resetStreamingState()
                    Log.i(TAG, "Mic unmuted: resuming AudioRecord capture.")
                }
                updateSnapshot { copy(isMicMuted = desiredMuted) }
            }

            // Drain any debug-injected PCM chunk sequentially on this single thread.
            val injected = injectedPcmQueue.poll()
            if (injected != null) {
                processInjectedBuffer(injected)
                continue
            }

            if (requestedMuted) {
                synchronized(wakeLock) {
                    if (running && requestedMuted && injectedPcmQueue.isEmpty() && !pendingCancelTurn && pendingSpeakTest == null) {
                        runCatching { wakeLock.wait(500L) }
                    }
                }
                continue
            }

            val recorder = ensureAudioRecordStarted()
            if (recorder == null) {
                synchronized(wakeLock) {
                    if (running && !requestedMuted && injectedPcmQueue.isEmpty()) {
                        runCatching { wakeLock.wait(1_000L) }
                    }
                }
                continue
            }

            val read = recorder.read(pcmReadBuffer, 0, CHUNK_SAMPLES)
            when {
                read > 0 -> processLiveChunk(pcmReadBuffer, read, SystemClock.elapsedRealtime())
                read == 0 -> Unit
                else -> {
                    Log.w(TAG, "AudioRecord.read returned error code $read; recycling capture.")
                    updateSnapshot { copy(lastError = "AudioRecord read error $read") }
                    stopAndReleaseAudioRecord()
                    synchronized(wakeLock) { runCatching { wakeLock.wait(300L) } }
                }
            }
        }

        releaseAllResources()
    }

    private fun processInjectedBuffer(fullPcm: ShortArray) {
        if (requestedMuted) {
            Log.w(TAG, "Ignoring injected PCM while mic is muted.")
            return
        }
        Log.i(TAG, "Injecting ${fullPcm.size} PCM samples (${fullPcm.size / 16} ms) into live microWakeWord pipeline...")
        val wasListening = coordinator.sessionState == AssistantSessionState.IDLE
        if (wasListening) {
            resetStreamingState()
        }
        var cursor = 0
        var simTimeMs = SystemClock.elapsedRealtime()
        while (running && !requestedMuted && cursor < fullPcm.size) {
            val count = minOf(CHUNK_SAMPLES, fullPcm.size - cursor)
            System.arraycopy(fullPcm, cursor, pcmReadBuffer, 0, count)
            processLiveChunk(pcmReadBuffer, count, simTimeMs)
            cursor += count
            simTimeMs += (count * 1000L) / PcmPreRollRingBuffer.SAMPLE_RATE_HZ
        }
        // Pad 1.2s of trailing silence so end-of-speech transitions naturally if wake triggered.
        if (coordinator.sessionState == AssistantSessionState.LISTENING || coordinator.sessionState == AssistantSessionState.WAKE_DETECTED) {
            pcmReadBuffer.fill(0)
            var padded = 0
            while (running && !requestedMuted && padded < 90 &&
                (coordinator.sessionState == AssistantSessionState.LISTENING || coordinator.sessionState == AssistantSessionState.WAKE_DETECTED)
            ) {
                processLiveChunk(pcmReadBuffer, CHUNK_SAMPLES, simTimeMs)
                simTimeMs += 20L
                padded++
            }
        }
        Log.i(TAG, "Injected PCM pass finished; sessionState=${coordinator.sessionState} detections=${coordinator.wakeDetectionsCount}")
    }

    private fun processLiveChunk(samples: ShortArray, count: Int, nowMs: Long) {
        val frontend = sharedFrontend
        val activeWake = wakeEngine
        val activeVad = vadEngine

        var detectedPhrase: String? = null
        var lastProb = activeWake?.lastProbability ?: 0f
        var vadSpeech = activeVad?.isSpeechActiveFromLatestGate() ?: false

        if (frontend != null && activeWake != null && activeWake.isInitialized) {
            val frames = frontend.processPcm16k(samples, 0, count, featureScratch, MAX_FRAMES_PER_CHUNK)
            val strideWidth = NativeMicroFrontend.FEATURE_SIZE
            for (f in 0 until frames) {
                val offset = f * strideWidth
                if (activeVad != null && activeVad.isInitialized) {
                    vadSpeech = activeVad.feedFeatureFrame(featureScratch, offset, nowMs)
                } else {
                    vadSpeech = true
                }
                val match = activeWake.feedFeatureFrame(
                    features = featureScratch,
                    frameOffset = offset,
                    vadSpeechGateOpen = vadSpeech,
                    nowMs = nowMs
                )
                lastProb = activeWake.lastProbability
                if (match != null && detectedPhrase == null) {
                    detectedPhrase = match
                    val resetAfterWake = coordinator.sessionState == AssistantSessionState.IDLE ||
                        coordinator.sessionState == AssistantSessionState.SPEAKING
                    if (resetAfterWake) {
                        activeWake.resetState()
                    }
                }
            }
        }

        coordinator.processPcmChunk(
            samples = samples,
            count = count,
            detectedWakePhrase = detectedPhrase,
            wakeProbability = lastProb,
            isVadSpeechActive = vadSpeech,
            nowMs = nowMs
        )
    }

    private fun ensureEnginesInitialized(targetWake: BundledWakeWord): Boolean {
        return runCatching {
            if (sharedFrontend == null) {
                sharedFrontend = NativeMicroFrontend(
                    sampleRateHz = PcmPreRollRingBuffer.SAMPLE_RATE_HZ,
                    stepSizeMs = NativeMicroFrontend.DEFAULT_STEP_SIZE_MS
                )
            }
            if (vadEngine == null) {
                vadEngine = MicroVadEngine(assets = assets).also { it.initialize() }
                Log.i(TAG, "Loaded microWakeWord v2 speech gate: ${WakeWordPolicy.SPEECH_GATE_VAD_MODEL_ID}")
            }
            if (wakeEngine == null) {
                wakeEngine = MicroWakeWordEngine(
                    bundledWakeWord = targetWake,
                    assets = assets,
                    vadEngine = vadEngine,
                    requireVadGate = true
                ).also {
                    it.initializeSync()
                    it.setSensitivityCutoffOffset(requestedSensitivityOffset)
                }
                Log.i(TAG, "Loaded microWakeWord v2 model: ${targetWake.modelId} ('${targetWake.displayPhrase}')")
            }
            updateSnapshot {
                copy(
                    activeWakeWord = targetWake,
                    isEngineLoaded = wakeEngine?.isInitialized == true,
                    isVadLoaded = vadEngine?.isInitialized == true,
                    lastError = null
                )
            }
            true
        }.getOrElse { err ->
            Log.e(TAG, "Failed initializing voice engines: ${err.message}", err)
            updateSnapshot {
                copy(
                    isEngineLoaded = wakeEngine?.isInitialized == true,
                    isVadLoaded = vadEngine?.isInitialized == true,
                    lastError = err.message ?: err.javaClass.simpleName
                )
            }
            false
        }
    }

    private fun reloadWakeWord(next: BundledWakeWord) {
        Log.i(TAG, "Hot-reloading wake word engine to ${next.modelId} ('${next.displayPhrase}')")
        wakeEngine?.releaseSync()
        wakeEngine = null
        coordinator.cancelActiveTurn(notifyIdle = true)
        coordinator.switchWakeWord(next)
        sharedFrontend?.reset()
        vadEngine?.reset()

        runCatching {
            val replacement = MicroWakeWordEngine(
                bundledWakeWord = next,
                assets = assets,
                vadEngine = vadEngine,
                requireVadGate = true
            ).apply {
                initializeSync()
                setSensitivityCutoffOffset(requestedSensitivityOffset)
            }
            wakeEngine = replacement
            Log.i(TAG, "Wake word switched cleanly to ${next.modelId} (cutoff=${"%.3f".format(replacement.effectiveCutoff)})")
            updateSnapshot {
                copy(
                    activeWakeWord = next,
                    isEngineLoaded = true,
                    lastError = null
                )
            }
        }.onFailure { err ->
            Log.e(TAG, "Failed hot-reloading wake word ${next.modelId}: ${err.message}", err)
            updateSnapshot {
                copy(
                    activeWakeWord = next,
                    isEngineLoaded = false,
                    lastError = err.message ?: err.javaClass.simpleName
                )
            }
        }
    }

    private fun resetStreamingState() {
        sharedFrontend?.reset()
        vadEngine?.reset()
        wakeEngine?.resetState()
        preRollBuffer.clear()
    }

    @SuppressLint("MissingPermission")
    private fun ensureAudioRecordStarted(): AudioRecord? {
        audioRecord?.let { existing ->
            if (existing.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                return existing
            }
        }
        stopAndReleaseAudioRecord()

        val minBuf = AudioRecord.getMinBufferSize(
            PcmPreRollRingBuffer.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            Log.e(TAG, "Invalid AudioRecord minBufferSize: $minBuf")
            updateSnapshot { copy(isAudioRecordActive = false, lastError = "Invalid minBufferSize $minBuf") }
            return null
        }

        val bufferSizeBytes = maxOf(minBuf * 2, MIN_AUDIO_BUFFER_BYTES)
        return runCatching {
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                PcmPreRollRingBuffer.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSizeBytes
            )
            check(record.state == AudioRecord.STATE_INITIALIZED) {
                "AudioRecord STATE_INITIALIZED failed (state=${record.state})"
            }

            var aecActive = false
            if (AcousticEchoCanceler.isAvailable()) {
                runCatching {
                    val canceler = AcousticEchoCanceler.create(record.audioSessionId)
                    if (canceler != null) {
                        canceler.enabled = true
                        aec = canceler
                        aecActive = canceler.enabled
                    }
                }
            }

            record.startRecording()
            audioRecord = record
            Log.i(TAG, "AudioRecord started: 16kHz PCM16 mono, buf=${bufferSizeBytes}B, VOICE_RECOGNITION, AEC=$aecActive")
            updateSnapshot {
                copy(
                    isAudioRecordActive = true,
                    isAecActive = aecActive,
                    lastError = null
                )
            }
            record
        }.getOrElse { err ->
            Log.e(TAG, "Failed starting AudioRecord: ${err.message}", err)
            stopAndReleaseAudioRecord()
            updateSnapshot {
                copy(
                    isAudioRecordActive = false,
                    isAecActive = false,
                    lastError = err.message ?: err.javaClass.simpleName
                )
            }
            null
        }
    }

    private fun stopAndReleaseAudioRecord() {
        runCatching { aec?.release() }
        aec = null
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            runCatching {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            }
            runCatching { rec.release() }
        }
        updateSnapshot { copy(isAudioRecordActive = false, isAecActive = false) }
    }

    private fun releaseAllResources() {
        stopAndReleaseAudioRecord()
        wakeEngine?.releaseSync()
        wakeEngine = null
        vadEngine?.release()
        vadEngine = null
        sharedFrontend?.close()
        sharedFrontend = null
        preRollBuffer.clear()
    }

    private fun updateSnapshot(transform: AudioPipelineSnapshot.() -> AudioPipelineSnapshot) {
        val next = snapshot.transform()
        if (next == snapshot) return
        snapshot = next
        onSnapshotChanged(next)
    }

    companion object {
        private const val TAG = "SingleOwnerAudioPipeline"
        private const val CHUNK_SAMPLES = 320 // 20 ms @ 16 kHz mono
        private const val MAX_FRAMES_PER_CHUNK = 8
        private const val MIN_AUDIO_BUFFER_BYTES = 32_768

        fun sensitivityOffsetForMode(mode: String?): Float = when (mode?.lowercase()) {
            "strict" -> 0.01f    // 0.98 cutoff
            "high" -> -0.04f     // 0.93 cutoff
            else -> 0.0f         // 0.97 manifest default ("balanced")
        }

        fun wakeWordForPhrase(phrase: String?): BundledWakeWord =
            BundledWakeWord.entries.firstOrNull {
                it.displayPhrase.equals(phrase?.trim(), ignoreCase = true) ||
                    it.modelId.equals(phrase?.trim(), ignoreCase = true)
            } ?: WakeWordPolicy.DEFAULT_WAKE_WORD
    }
}
