package ai.openbot.satellite.core.contracts

/** Outcome of a voice turn whose microphone audio was streamed live to a remote assistant. */
class LiveVoiceResult(
    /** False when the remote side never took the audio, so the turn can safely be handled elsewhere. */
    val accepted: Boolean,
    val transcript: String? = null,
    val replyText: String? = null,
    val replyPcm16Le: ByteArray = ByteArray(0),
    val replySampleRateHz: Int = 16_000,
    val replyChannels: Int = 1,
    val replyMediaUrl: String? = null,
    val continueConversation: Boolean = false,
    val error: String? = null
)

/** One live utterance. [write], [end] and [cancel] never block, so the capture thread may call them. */
interface LiveVoiceStream {
    fun write(samples: ShortArray, count: Int)
    fun end()
    fun cancel()
    suspend fun awaitResult(): LiveVoiceResult

    /** Tells the remote assistant that the spoken reply finished playing. */
    fun playbackFinished() {}
}
