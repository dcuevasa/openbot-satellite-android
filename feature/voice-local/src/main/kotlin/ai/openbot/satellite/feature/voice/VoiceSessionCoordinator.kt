package ai.openbot.satellite.feature.voice

import ai.openbot.satellite.core.contracts.LiveVoiceStream
import ai.openbot.satellite.core.contracts.AssistantSessionState
import ai.openbot.satellite.core.contracts.BundledWakeWord
import ai.openbot.satellite.core.contracts.WakeWordPolicy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class EndOfSpeechDecision {
    CONTINUE_LISTENING,
    END_OF_SPEECH,
    NO_SPEECH_TIMEOUT
}

/**
 * Combines `vad.tflite` speech activity and normalized RMS energy to decide when
 * the user has finished speaking or timed out without speaking.
 */
class EndOfSpeechDetector(
    val minListenMs: Long = 900L,
    val endSilenceMs: Long = 950L,
    val noSpeechTimeoutMs: Long = 4_500L,
    val maxListenMs: Long = 10_000L,
    private val rmsSpeechFloor: Float = 0.22f
) {
    private var sawSpeech: Boolean = false
    private var lastSpeechElapsedMs: Long = 0L

    fun reset() {
        sawSpeech = false
        lastSpeechElapsedMs = 0L
    }

    fun hasSeenSpeech(): Boolean = sawSpeech

    fun evaluate(
        isVadSpeechActive: Boolean,
        normalizedRms: Float,
        elapsedListenMs: Long
    ): EndOfSpeechDecision {
        val speechPresent = isVadSpeechActive || normalizedRms >= rmsSpeechFloor
        if (speechPresent) {
            sawSpeech = true
            lastSpeechElapsedMs = elapsedListenMs
        }

        if (elapsedListenMs >= maxListenMs) {
            return if (sawSpeech) EndOfSpeechDecision.END_OF_SPEECH else EndOfSpeechDecision.NO_SPEECH_TIMEOUT
        }

        if (sawSpeech) {
            val silenceMs = elapsedListenMs - lastSpeechElapsedMs
            if (elapsedListenMs >= minListenMs && silenceMs >= endSilenceMs) {
                return EndOfSpeechDecision.END_OF_SPEECH
            }
            return EndOfSpeechDecision.CONTINUE_LISTENING
        }

        return if (elapsedListenMs >= noSpeechTimeoutMs) {
            EndOfSpeechDecision.NO_SPEECH_TIMEOUT
        } else {
            EndOfSpeechDecision.CONTINUE_LISTENING
        }
    }
}

enum class LocalTier0ActionKind {
    NONE,
    CANCEL,
    MUTE_MIC,
    DIM_SCREEN,
    TIME_CHECK,
    SET_TIMER,
    CANCEL_TIMER
}

data class LocalTurnOutcome(
    val promptSummary: String,
    val replyText: String,
    val sourceLabel: String = "On-Device M3",
    val actionKind: LocalTier0ActionKind = LocalTier0ActionKind.NONE,
    val timerDurationSec: Int? = null
)

/**
 * Pure-Kotlin offline Tier-0 intent matcher + Milestone 3 local capture acknowledgement.
 *
 * Tier-0 rules operate with zero network/cloud dependency and remain ready for M4 STT
 * transcripts and offline degradation mode.
 */
object LocalOfflineTurnHandler {

    private val timerRegex = Regex(
        """\b(?:set|start)\s+(?:a\s+)?(?:timer\s+for|(\d+)\s*(second|seconds|sec|secs|minute|minutes|min|mins)\s+timer)(?:\s+(\d+)\s*(second|seconds|sec|secs|minute|minutes|min|mins))?\b""",
        RegexOption.IGNORE_CASE
    )
    private val simpleTimerRegex = Regex(
        """\btimer\s+(?:for\s+)?(\d+)\s*(second|seconds|sec|secs|minute|minutes|min|mins)\b""",
        RegexOption.IGNORE_CASE
    )

    fun evaluateTier0Command(transcript: String, nowMs: Long = System.currentTimeMillis()): LocalTurnOutcome? {
        val norm = transcript.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ").trim()
        if (norm.isEmpty()) return null

        return when {
            norm in setOf("stop", "cancel", "never mind", "nevermind", "be quiet") -> LocalTurnOutcome(
                promptSummary = transcript.trim(),
                replyText = "Okay, cancelled.",
                sourceLabel = "Tier-0 Offline",
                actionKind = LocalTier0ActionKind.CANCEL
            )
            norm.contains("cancel timer") || norm.contains("stop timer") || norm.contains("clear timer") -> LocalTurnOutcome(
                promptSummary = transcript.trim(),
                replyText = "Cancelled the active timer.",
                sourceLabel = "Tier-0 Offline",
                actionKind = LocalTier0ActionKind.CANCEL_TIMER
            )
            norm.contains("mute mic") || norm.contains("mute microphone") || norm == "mute" -> LocalTurnOutcome(
                promptSummary = transcript.trim(),
                replyText = "Microphone muted.",
                sourceLabel = "Tier-0 Offline",
                actionKind = LocalTier0ActionKind.MUTE_MIC
            )
            norm.contains("dim screen") || norm.contains("night mode") || norm.contains("dim display") -> LocalTurnOutcome(
                promptSummary = transcript.trim(),
                replyText = "Enabling night dim mode.",
                sourceLabel = "Tier-0 Offline",
                actionKind = LocalTier0ActionKind.DIM_SCREEN
            )
            norm.contains("what time") || norm == "time" || norm.contains("current time") -> {
                val timeText = SimpleDateFormat("HH:mm", Locale.US).format(Date(nowMs))
                LocalTurnOutcome(
                    promptSummary = transcript.trim(),
                    replyText = "It's $timeText.",
                    sourceLabel = "Tier-0 Offline",
                    actionKind = LocalTier0ActionKind.TIME_CHECK
                )
            }
            else -> parseTimer(transcript, norm)
        }
    }

    private fun parseTimer(raw: String, norm: String): LocalTurnOutcome? {
        val match = timerRegex.find(norm) ?: simpleTimerRegex.find(norm) ?: return null
        val groups = match.groupValues.drop(1).filter { it.isNotBlank() }
        if (groups.size < 2) return null
        val qty = groups[0].toIntOrNull()?.coerceIn(1, 3600) ?: return null
        val unit = groups[1]
        val isMinutes = unit.startsWith("min")
        val durationSec = if (isMinutes) qty * 60 else qty
        val unitLabel = if (isMinutes) (if (qty == 1) "minute" else "minutes") else (if (qty == 1) "second" else "seconds")
        return LocalTurnOutcome(
            promptSummary = raw.trim(),
            replyText = "Starting a $qty $unitLabel timer.",
            sourceLabel = "Tier-0 Offline",
            actionKind = LocalTier0ActionKind.SET_TIMER,
            timerDurationSec = durationSec
        )
    }

    fun buildM3AudioCapturedReply(
        activeWakePhrase: String,
        speechDurationMs: Long,
        preRollMs: Int,
        nowMs: Long = System.currentTimeMillis()
    ): LocalTurnOutcome {
        val secs = (speechDurationMs.coerceAtLeast(100L) / 1000f)
        val secsFormatted = String.format(Locale.US, "%.1f", secs)
        val clock = SimpleDateFormat("HH:mm", Locale.US).format(Date(nowMs))
        return LocalTurnOutcome(
            promptSummary = "$activeWakePhrase • ${secsFormatted}s voice captured (${preRollMs}ms pre-roll)",
            replyText = "Captured $secsFormatted seconds locally at $clock. Ready for OpenBot Gateway.",
            sourceLabel = "On-Device M3"
        )
    }
}

interface VoiceTurnDelegate {
    fun onUtteranceCaptured(
        turnToken: Long,
        pcm16kSamples: ShortArray,
        listenDurationMs: Long,
        activeWakePhrase: String
    )

    /** Called at wake, on the capture thread. Return a stream to receive the microphone audio live. */
    fun openLiveStream(activeWakePhrase: String): LiveVoiceStream? = null

    /** Replaces [onUtteranceCaptured] for a turn that was streamed live; [stream] is already ended. */
    fun onStreamedUtterance(
        turnToken: Long,
        stream: LiveVoiceStream,
        pcm16kSamples: ShortArray,
        listenDurationMs: Long,
        activeWakePhrase: String
    ) = onUtteranceCaptured(turnToken, pcm16kSamples, listenDurationMs, activeWakePhrase)
}

interface VoiceCoordinatorListener {
    fun onSessionStateChanged(state: AssistantSessionState, displayText: String?) {}
    fun onLiveRmsChanged(rms: Float) {}
    fun onWakeDetected(phrase: String, probability: Float) {}
    fun onTurnCompleted(outcome: LocalTurnOutcome) {}
    fun onTtsSpeakRequested(text: String, onFinished: () -> Unit) {}
    fun onTtsStopRequested() {}
}

/**
 * Pure-Kotlin session state machine bridging the pre-roll ring buffer, wake word,
 * VAD end-of-speech detector, Tier-0 offline handler, and TTS barge-in.
 *
 * Enforces `0 Hz` idle UI discipline: zero RMS callbacks are emitted while in `IDLE`.
 */
class VoiceSessionCoordinator(
    private val preRollBuffer: PcmPreRollRingBuffer = PcmPreRollRingBuffer(),
    private val endOfSpeechDetector: EndOfSpeechDetector = EndOfSpeechDetector(),
    private val listener: VoiceCoordinatorListener,
    initialWakeWord: BundledWakeWord = WakeWordPolicy.DEFAULT_WAKE_WORD,
    private val rmsMinEmitIntervalMs: Long = 33L,
    private val wakeBriefHoldMs: Long = 160L,
    private val wallClockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val utteranceBuffer = ShortArray(MAX_UTTERANCE_SAMPLES)
    private var utteranceLength: Int = 0

    @Volatile
    var sessionState: AssistantSessionState = AssistantSessionState.IDLE
        private set

    @Volatile
    var activeWakeWord: BundledWakeWord = initialWakeWord
        private set

    @Volatile
    var isMuted: Boolean = false
        private set

    @Volatile
    var wakeDetectionsCount: Long = 0L
        private set

    @Volatile
    var lastWakeProbability: Float = 0f
        private set

    @Volatile
    var lastCapturedUtteranceSamples: Int = 0
        private set

    private var stateEnteredAtMs: Long = 0L
    private var lastRmsEmitAtMs: Long = 0L
    private var smoothedRms: Float = 0f
    private var activeSpeakToken: Long = 0L
    @Volatile var turnDelegate: VoiceTurnDelegate? = null
    @Volatile private var externalSpeakerStop: (() -> Unit)? = null
    @Volatile private var pendingFollowUpWake: Boolean = false
    @Volatile private var liveStream: LiveVoiceStream? = null

    /**
     * Processes one sequential 16 kHz PCM chunk from the single-owner capture loop.
     */
    fun processPcmChunk(
        samples: ShortArray,
        count: Int,
        detectedWakePhrase: String?,
        wakeProbability: Float,
        isVadSpeechActive: Boolean,
        nowMs: Long
    ) {
        if (count <= 0 || isMuted) return

        if (pendingFollowUpWake && sessionState == AssistantSessionState.IDLE) {
            pendingFollowUpWake = false
            enterWakeDetected(activeWakeWord.displayPhrase, 1.0f, nowMs)
            return
        }

        // Always keep pre-roll ring buffer fresh while listening for wake word or barge-in.
        if (sessionState == AssistantSessionState.IDLE || sessionState == AssistantSessionState.SPEAKING) {
            preRollBuffer.write(samples, 0, count)
        }

        when (sessionState) {
            AssistantSessionState.IDLE -> {
                if (detectedWakePhrase != null) {
                    enterWakeDetected(detectedWakePhrase, wakeProbability, nowMs)
                }
            }

            AssistantSessionState.WAKE_DETECTED -> {
                appendUtteranceSamples(samples, count)
                if (nowMs - stateEnteredAtMs >= wakeBriefHoldMs) {
                    sessionState = AssistantSessionState.LISTENING
                    stateEnteredAtMs = nowMs
                    lastRmsEmitAtMs = 0L
                    endOfSpeechDetector.reset()
                    listener.onSessionStateChanged(
                        AssistantSessionState.LISTENING,
                        "“${activeWakeWord.displayPhrase}” — Listening…"
                    )
                }
            }

            AssistantSessionState.LISTENING -> {
                appendUtteranceSamples(samples, count)
                val rawRms = AudioLevelMath.computeNormalizedRms(samples, 0, count)
                smoothedRms = AudioLevelMath.smoothEnvelope(smoothedRms, rawRms)
                if (nowMs - lastRmsEmitAtMs >= rmsMinEmitIntervalMs) {
                    lastRmsEmitAtMs = nowMs
                    listener.onLiveRmsChanged(smoothedRms)
                }
                val elapsed = (nowMs - stateEnteredAtMs).coerceAtLeast(0L)
                when (endOfSpeechDetector.evaluate(isVadSpeechActive, smoothedRms, elapsed)) {
                    EndOfSpeechDecision.CONTINUE_LISTENING -> Unit
                    EndOfSpeechDecision.NO_SPEECH_TIMEOUT -> {
                        returnToIdle(resetUtterance = true)
                    }
                    EndOfSpeechDecision.END_OF_SPEECH -> {
                        finishListeningAndRespond(elapsed, nowMs)
                    }
                }
            }

            AssistantSessionState.THINKING -> {
                // Brief local processing state; synchronous response fires immediately below.
            }

            AssistantSessionState.SPEAKING, AssistantSessionState.ANNOUNCING -> {
                if (detectedWakePhrase != null) {
                    // Wake-word barge-in stops TTS and remote playback immediately and opens a new turn.
                    activeSpeakToken++
                    externalSpeakerStop?.invoke()
                    externalSpeakerStop = null
                    listener.onTtsStopRequested()
                    enterWakeDetected(detectedWakePhrase, wakeProbability, nowMs)
                }
            }

            AssistantSessionState.OFFLINE_DEGRADED -> {
                if (detectedWakePhrase != null) {
                    enterWakeDetected(detectedWakePhrase, wakeProbability, nowMs)
                }
            }
        }
    }

    fun setMuted(muted: Boolean): Boolean {
        if (isMuted == muted) return false
        isMuted = muted
        if (muted) {
            preRollBuffer.clear()
            utteranceLength = 0
            smoothedRms = 0f
            cancelActiveTurn(notifyIdle = true)
        }
        return true
    }

    fun switchWakeWord(next: BundledWakeWord): Boolean {
        if (activeWakeWord == next) return false
        activeWakeWord = next
        cancelLiveStream()
        preRollBuffer.clear()
        utteranceLength = 0
        endOfSpeechDetector.reset()
        return true
    }

    fun triggerLocalSpeakTest(replyText: String, promptSummary: String = "Offline TTS Check") {
        if (sessionState == AssistantSessionState.SPEAKING) {
            cancelActiveTurn(notifyIdle = true)
            return
        }
        val outcome = LocalTurnOutcome(
            promptSummary = promptSummary,
            replyText = replyText,
            sourceLabel = "Offline TTS"
        )
        sessionState = AssistantSessionState.SPEAKING
        listener.onSessionStateChanged(AssistantSessionState.SPEAKING, outcome.replyText)
        listener.onTurnCompleted(outcome)
        val token = ++activeSpeakToken
        listener.onTtsSpeakRequested(outcome.replyText) {
            if (token == activeSpeakToken && sessionState == AssistantSessionState.SPEAKING) {
                returnToIdle(resetUtterance = true)
            }
        }
    }

    fun updateActiveTurnCaption(turnToken: Long, state: AssistantSessionState, caption: String) {
        if (turnToken != activeSpeakToken || sessionState == AssistantSessionState.IDLE) return
        sessionState = state
        listener.onSessionStateChanged(state, caption)
    }

    fun speakDelegatedReply(
        turnToken: Long,
        outcome: LocalTurnOutcome,
        externalSpeaker: ((onDone: () -> Unit) -> Unit)? = null,
        listenForFollowUp: Boolean = false
    ) {
        if (turnToken != activeSpeakToken || isMuted) return
        externalSpeakerStop?.invoke()
        externalSpeakerStop = null
        sessionState = AssistantSessionState.SPEAKING
        listener.onTurnCompleted(outcome)
        listener.onSessionStateChanged(AssistantSessionState.SPEAKING, outcome.replyText)
        val finishCallback: () -> Unit = {
            if (turnToken == activeSpeakToken && sessionState == AssistantSessionState.SPEAKING) {
                externalSpeakerStop = null
                if (listenForFollowUp && !isMuted) {
                    pendingFollowUpWake = true
                    sessionState = AssistantSessionState.IDLE
                } else {
                    returnToIdle(resetUtterance = true)
                }
            }
        }
        if (externalSpeaker != null) {
            externalSpeaker(finishCallback)
        } else {
            listener.onTtsSpeakRequested(outcome.replyText, finishCallback)
        }
    }

    fun presentProactiveAnnouncement(
        text: String,
        sourceLabel: String = "OpenBot Gateway",
        externalSpeaker: ((onDone: () -> Unit) -> Unit)? = null,
        listenForFollowUp: Boolean = false
    ) {
        if (isMuted || text.isBlank()) return
        externalSpeakerStop?.invoke()
        externalSpeakerStop = null
        listener.onTtsStopRequested()
        val token = ++activeSpeakToken
        sessionState = AssistantSessionState.ANNOUNCING
        listener.onTurnCompleted(LocalTurnOutcome(promptSummary = sourceLabel, replyText = text, sourceLabel = sourceLabel))
        listener.onSessionStateChanged(AssistantSessionState.ANNOUNCING, text)
        val finishCallback: () -> Unit = {
            if (token == activeSpeakToken && sessionState == AssistantSessionState.ANNOUNCING) {
                externalSpeakerStop = null
                if (listenForFollowUp && !isMuted) {
                    pendingFollowUpWake = true
                    sessionState = AssistantSessionState.IDLE
                } else {
                    returnToIdle(resetUtterance = true)
                }
            }
        }
        if (externalSpeaker != null) {
            externalSpeaker(finishCallback)
        } else {
            listener.onTtsSpeakRequested(text, finishCallback)
        }
    }

    fun setExternalSpeakerStopper(stopper: (() -> Unit)?) {
        externalSpeakerStop = stopper
    }

    fun cancelActiveTurn(notifyIdle: Boolean = true) {
        val wasActive = sessionState != AssistantSessionState.IDLE
        activeSpeakToken++
        cancelLiveStream()
        externalSpeakerStop?.invoke()
        externalSpeakerStop = null
        if (sessionState == AssistantSessionState.SPEAKING || sessionState == AssistantSessionState.ANNOUNCING) {
            listener.onTtsStopRequested()
        }
        endOfSpeechDetector.reset()
        smoothedRms = 0f
        utteranceLength = 0
        sessionState = AssistantSessionState.IDLE
        if (notifyIdle && wasActive) {
            listener.onSessionStateChanged(AssistantSessionState.IDLE, null)
        }
    }

    fun isPlaybackDuckingRecommended(): Boolean =
        sessionState == AssistantSessionState.SPEAKING || sessionState == AssistantSessionState.ANNOUNCING

    private fun enterWakeDetected(phrase: String, probability: Float, nowMs: Long) {
        wakeDetectionsCount++
        lastWakeProbability = probability
        utteranceLength = preRollBuffer.copyLatestInto(utteranceBuffer, utteranceBuffer.size)
        smoothedRms = 0.25f
        endOfSpeechDetector.reset()
        sessionState = AssistantSessionState.WAKE_DETECTED
        stateEnteredAtMs = nowMs
        listener.onWakeDetected(phrase, probability)
        cancelLiveStream()
        liveStream = turnDelegate?.openLiveStream(phrase)?.also { it.write(utteranceBuffer, utteranceLength) }
        listener.onSessionStateChanged(AssistantSessionState.WAKE_DETECTED, "“$phrase”")
    }

    private fun finishListeningAndRespond(listenDurationMs: Long, nowMs: Long) {
        lastCapturedUtteranceSamples = utteranceLength
        val captured = utteranceBuffer.copyOf(utteranceLength)
        val token = ++activeSpeakToken
        sessionState = AssistantSessionState.THINKING
        stateEnteredAtMs = nowMs
        val delegate = turnDelegate
        val stream = liveStream
        liveStream = null
        if (delegate != null) {
            listener.onSessionStateChanged(AssistantSessionState.THINKING, "Working on it…")
            if (stream != null) {
                stream.end()
                delegate.onStreamedUtterance(token, stream, captured, listenDurationMs, activeWakeWord.displayPhrase)
            } else {
                delegate.onUtteranceCaptured(token, captured, listenDurationMs, activeWakeWord.displayPhrase)
            }
            return
        }
        listener.onSessionStateChanged(AssistantSessionState.THINKING, "Processing locally…")

        val outcome = LocalOfflineTurnHandler.buildM3AudioCapturedReply(
            activeWakePhrase = activeWakeWord.displayPhrase,
            speechDurationMs = listenDurationMs,
            preRollMs = PcmPreRollRingBuffer.DEFAULT_PRE_ROLL_MS,
            nowMs = wallClockMs()
        )

        sessionState = AssistantSessionState.SPEAKING
        stateEnteredAtMs = nowMs
        listener.onTurnCompleted(outcome)
        listener.onSessionStateChanged(AssistantSessionState.SPEAKING, outcome.replyText)

        listener.onTtsSpeakRequested(outcome.replyText) {
            if (token == activeSpeakToken && sessionState == AssistantSessionState.SPEAKING) {
                returnToIdle(resetUtterance = true)
            }
        }
    }

    private fun cancelLiveStream() {
        liveStream?.cancel()
        liveStream = null
    }

    private fun returnToIdle(resetUtterance: Boolean) {
        activeSpeakToken++
        cancelLiveStream()
        if (resetUtterance) utteranceLength = 0
        smoothedRms = 0f
        endOfSpeechDetector.reset()
        sessionState = AssistantSessionState.IDLE
        listener.onSessionStateChanged(AssistantSessionState.IDLE, null)
    }

    private fun appendUtteranceSamples(src: ShortArray, count: Int) {
        val space = utteranceBuffer.size - utteranceLength
        if (space <= 0) return
        val copy = minOf(space, count)
        System.arraycopy(src, 0, utteranceBuffer, utteranceLength, copy)
        utteranceLength += copy
        liveStream?.write(src, copy)
    }

    companion object {
        // 10 seconds @ 16 kHz mono pre-allocated once per pipeline lifecycle.
        const val MAX_UTTERANCE_SAMPLES: Int = PcmPreRollRingBuffer.SAMPLE_RATE_HZ * 10
    }
}
