package ai.openbot.satellite.feature.voice

import ai.openbot.satellite.core.contracts.LiveVoiceResult
import ai.openbot.satellite.core.contracts.LiveVoiceStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSessionLiveStreamTest {
    private class FakeStream : LiveVoiceStream {
        var samples = 0
        var ended = false
        var cancelled = false
        override fun write(samples: ShortArray, count: Int) {
            this.samples += count
        }

        override fun end() {
            ended = true
        }

        override fun cancel() {
            cancelled = true
        }

        override suspend fun awaitResult() = LiveVoiceResult(accepted = true)
    }

    private class FakeDelegate(private val stream: FakeStream?) : VoiceTurnDelegate {
        var plain = 0
        var streamed = 0
        var capturedSamples = 0

        override fun openLiveStream(activeWakePhrase: String) = stream

        override fun onUtteranceCaptured(
            turnToken: Long,
            pcm16kSamples: ShortArray,
            listenDurationMs: Long,
            activeWakePhrase: String
        ) {
            plain++
        }

        override fun onStreamedUtterance(
            turnToken: Long,
            stream: LiveVoiceStream,
            pcm16kSamples: ShortArray,
            listenDurationMs: Long,
            activeWakePhrase: String
        ) {
            streamed++
            capturedSamples = pcm16kSamples.size
        }
    }

    private val chunk = ShortArray(160) { 100 }

    private fun coordinator(delegate: VoiceTurnDelegate) = VoiceSessionCoordinator(
        preRollBuffer = PcmPreRollRingBuffer(capacitySamples = 1600),
        endOfSpeechDetector = EndOfSpeechDetector(
            minListenMs = 200L,
            endSilenceMs = 200L,
            noSpeechTimeoutMs = 1_000L,
            maxListenMs = 5_000L
        ),
        listener = object : VoiceCoordinatorListener {},
        wakeBriefHoldMs = 100L
    ).also { it.turnDelegate = delegate }

    private fun VoiceSessionCoordinator.chunkAt(nowMs: Long, speech: Boolean, wake: String? = null) =
        processPcmChunk(chunk, chunk.size, wake, 0.9f, speech, nowMs)

    @Test
    fun streamsPreRollAndLiveChunksThenEnds() {
        val stream = FakeStream()
        val delegate = FakeDelegate(stream)
        val coordinator = coordinator(delegate)

        coordinator.chunkAt(0, speech = false)
        coordinator.chunkAt(10, speech = true, wake = "Okay Nabu")
        assertTrue("pre-roll is sent at wake", stream.samples > 0)
        val atWake = stream.samples
        coordinator.chunkAt(120, speech = true)
        assertTrue("audio flows while listening", stream.samples > atWake && !stream.ended)
        coordinator.chunkAt(200, speech = true)
        listOf(700L, 1_000L, 1_300L).forEach { coordinator.chunkAt(it, speech = false) }

        assertTrue(stream.ended)
        assertEquals(1, delegate.streamed)
        assertEquals(0, delegate.plain)
        assertEquals(delegate.capturedSamples, stream.samples)
    }

    @Test
    fun cancelAndMuteAbortTheStream() {
        for (stop in listOf<(VoiceSessionCoordinator) -> Unit>({ it.cancelActiveTurn() }, { it.setMuted(true) })) {
            val stream = FakeStream()
            val coordinator = coordinator(FakeDelegate(stream))
            coordinator.chunkAt(10, speech = true, wake = "Okay Nabu")
            stop(coordinator)
            assertTrue(stream.cancelled)
        }
    }

    @Test
    fun withoutStreamTheBufferedPathIsUsed() {
        val delegate = FakeDelegate(null)
        val coordinator = coordinator(delegate)
        coordinator.chunkAt(10, speech = true, wake = "Okay Nabu")
        coordinator.chunkAt(120, speech = true)
        coordinator.chunkAt(200, speech = true)
        listOf(700L, 1_000L, 1_300L).forEach { coordinator.chunkAt(it, speech = false) }
        assertEquals(1, delegate.plain)
        assertEquals(0, delegate.streamed)
    }
}
