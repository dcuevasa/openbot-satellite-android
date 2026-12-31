package ai.openbot.satellite.feature.voice

import ai.openbot.satellite.core.contracts.AssistantSessionState
import ai.openbot.satellite.core.contracts.BundledWakeWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class VoiceSessionCoordinatorTest {

    private fun makeSpeechChunk(): ShortArray = ShortArray(320) { i ->
        (sin(2.0 * PI * 320.0 * i / 16000.0) * 5000.0).toInt().toShort()
    }

    private fun makeSilenceChunk(): ShortArray = ShortArray(320)

    @Test
    fun `emits zero rms in idle and completes wake listen think speak idle cycle`() {
        val states = mutableListOf<AssistantSessionState>()
        var rmsEmitsInIdle = 0
        var rmsEmitsInListening = 0
        var ttsFinishCallback: (() -> Unit)? = null
        var ttsStopped = false
        val completedTurns = mutableListOf<LocalTurnOutcome>()

        lateinit var coordinator: VoiceSessionCoordinator
        coordinator = VoiceSessionCoordinator(
            preRollBuffer = PcmPreRollRingBuffer(capacitySamples = 1600),
            endOfSpeechDetector = EndOfSpeechDetector(
                minListenMs = 200L,
                endSilenceMs = 200L,
                noSpeechTimeoutMs = 1_000L,
                maxListenMs = 5_000L
            ),
            rmsMinEmitIntervalMs = 30L,
            wakeBriefHoldMs = 100L,
            listener = object : VoiceCoordinatorListener {
                override fun onSessionStateChanged(state: AssistantSessionState, displayText: String?) {
                    states.add(state)
                }

                override fun onLiveRmsChanged(rms: Float) {
                    if (coordinator.sessionState == AssistantSessionState.IDLE) {
                        rmsEmitsInIdle++
                    } else if (coordinator.sessionState == AssistantSessionState.LISTENING) {
                        rmsEmitsInListening++
                    }
                }

                override fun onTurnCompleted(outcome: LocalTurnOutcome) {
                    completedTurns.add(outcome)
                }

                override fun onTtsSpeakRequested(text: String, onFinished: () -> Unit) {
                    ttsFinishCallback = onFinished
                }

                override fun onTtsStopRequested() {
                    ttsStopped = true
                }
            }
        )

        val speech = makeSpeechChunk()
        val silence = makeSilenceChunk()

        // Feed idle audio: strictly zero RMS callbacks emitted to UI.
        coordinator.processPcmChunk(silence, silence.size, null, 0f, false, nowMs = 100L)
        coordinator.processPcmChunk(speech, speech.size, null, 0.1f, true, nowMs = 120L)
        assertEquals(0, rmsEmitsInIdle)
        assertEquals(AssistantSessionState.IDLE, coordinator.sessionState)

        // Trigger wake word -> WAKE_DETECTED -> LISTENING.
        coordinator.processPcmChunk(speech, speech.size, "Okay Nabu", 0.99f, true, nowMs = 200L)
        assertEquals(AssistantSessionState.WAKE_DETECTED, coordinator.sessionState)
        coordinator.processPcmChunk(speech, speech.size, null, 0.1f, true, nowMs = 320L)
        assertEquals(AssistantSessionState.LISTENING, coordinator.sessionState)

        // Live speech emits RMS, trailing silence decays envelope and triggers end-of-speech -> THINKING -> SPEAKING.
        coordinator.processPcmChunk(speech, speech.size, null, 0f, true, nowMs = 400L)
        for (t in listOf(460L, 520L, 580L, 640L, 700L, 780L, 880L)) {
            if (coordinator.sessionState == AssistantSessionState.LISTENING) {
                coordinator.processPcmChunk(silence, silence.size, null, 0f, false, nowMs = t)
            }
        }

        assertTrue(rmsEmitsInListening >= 1)
        assertEquals(AssistantSessionState.SPEAKING, coordinator.sessionState)
        assertEquals(1, completedTurns.size)
        assertTrue(states.contains(AssistantSessionState.THINKING))
        assertNotNull(ttsFinishCallback)

        // Finish TTS -> returns to IDLE.
        ttsFinishCallback?.invoke()
        assertEquals(AssistantSessionState.IDLE, coordinator.sessionState)

        // Verify tap-to-interrupt cancels active speaking turn cleanly.
        coordinator.triggerLocalSpeakTest("Testing interrupt.")
        assertEquals(AssistantSessionState.SPEAKING, coordinator.sessionState)
        coordinator.cancelActiveTurn()
        assertTrue(ttsStopped)
        assertEquals(AssistantSessionState.IDLE, coordinator.sessionState)
    }

    @Test
    fun `mute wipes pre-roll and blocks wake triggers while phrase switch updates state`() {
        var detections = 0
        val preRoll = PcmPreRollRingBuffer(capacitySamples = 1600)
        val coordinator = VoiceSessionCoordinator(
            preRollBuffer = preRoll,
            listener = object : VoiceCoordinatorListener {
                override fun onWakeDetected(phrase: String, probability: Float) {
                    detections++
                }
            }
        )

        val speech = makeSpeechChunk()
        coordinator.processPcmChunk(speech, speech.size, null, 0f, true, nowMs = 100L)
        assertTrue(preRoll.availableSamples > 0)

        coordinator.setMuted(true)
        assertEquals(0, preRoll.availableSamples)
        coordinator.processPcmChunk(speech, speech.size, "Okay Nabu", 0.99f, true, nowMs = 200L)
        assertEquals(0, detections)
        assertEquals(AssistantSessionState.IDLE, coordinator.sessionState)

        coordinator.setMuted(false)
        assertTrue(coordinator.switchWakeWord(BundledWakeWord.HEY_JARVIS))
        assertEquals(BundledWakeWord.HEY_JARVIS, coordinator.activeWakeWord)
        coordinator.processPcmChunk(speech, speech.size, "Hey Jarvis", 0.99f, true, nowMs = 300L)
        assertEquals(1, detections)
    }

    @Test
    fun `tier 0 offline turn handler matches core local commands`() {
        val timeReply = LocalOfflineTurnHandler.evaluateTier0Command("what time is it", nowMs = 1_700_000_000_000L)
        assertEquals(LocalTier0ActionKind.TIME_CHECK, timeReply?.actionKind)

        val timerReply = LocalOfflineTurnHandler.evaluateTier0Command("set timer for 5 minutes")
        assertEquals(LocalTier0ActionKind.SET_TIMER, timerReply?.actionKind)
        assertEquals(300, timerReply?.timerDurationSec)

        val cancelTimer = LocalOfflineTurnHandler.evaluateTier0Command("cancel timer")
        assertEquals(LocalTier0ActionKind.CANCEL_TIMER, cancelTimer?.actionKind)

        val muteReply = LocalOfflineTurnHandler.evaluateTier0Command("mute microphone")
        assertEquals(LocalTier0ActionKind.MUTE_MIC, muteReply?.actionKind)

        val dimReply = LocalOfflineTurnHandler.evaluateTier0Command("dim screen")
        assertEquals(LocalTier0ActionKind.DIM_SCREEN, dimReply?.actionKind)
    }

    @Test
    fun `end of speech detector returns no speech timeout when silent`() {
        val eos = EndOfSpeechDetector(minListenMs = 900L, endSilenceMs = 950L, noSpeechTimeoutMs = 2_000L)
        assertEquals(EndOfSpeechDecision.CONTINUE_LISTENING, eos.evaluate(false, 0.02f, 500L))
        assertEquals(EndOfSpeechDecision.NO_SPEECH_TIMEOUT, eos.evaluate(false, 0.02f, 2_050L))
    }
}
