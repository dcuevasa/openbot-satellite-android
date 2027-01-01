package ai.openbot.satellite.feature.ha

import ai.openbot.satellite.core.contracts.LiveVoiceResult
import ai.openbot.satellite.core.contracts.LiveVoiceStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/**
 * Transport-neutral live utterance: capture-thread writes are queued and a sender thread
 * performs the socket I/O. Replies are collected until the protocol session calls [complete].
 */
internal abstract class QueuedLiveVoiceStream(private val replyTimeoutMs: Long) : LiveVoiceStream {
    private sealed interface Command {
        class Audio(val pcm: ByteArray) : Command
        object End : Command
        object Cancel : Command
    }

    private val queue = LinkedBlockingQueue<Command>()
    private val result = CompletableDeferred<LiveVoiceResult>()

    @Volatile var accepted = false
    @Volatile var transcript: String? = null
    @Volatile var replyText: String? = null
    @Volatile var mediaUrl: String? = null
    @Volatile var continueConversation = false
    @Volatile var replyRateHz = 16_000
    @Volatile var replyChannels = 1
    private val replyAudio = ByteArrayOutputStream()

    val isFinished: Boolean get() = result.isCompleted

    /** Runs on the sender thread before any audio; false means the remote side refused the turn. */
    protected abstract fun begin(): Boolean
    protected abstract fun sendAudio(pcm: ByteArray)
    protected abstract fun sendEnd()
    protected abstract fun sendAbort()
    protected open fun onFinished() {}

    fun startSending() {
        thread(isDaemon = true, name = "orbit-ha-voice") {
            try {
                if (!begin()) {
                    sendAbort()
                    complete("Home Assistant did not accept the voice request")
                    return@thread
                }
                while (true) {
                    when (val command = queue.take()) {
                        is Command.Audio -> if (!isFinished) sendAudio(command.pcm)
                        Command.End -> {
                            if (!isFinished) sendEnd()
                            return@thread
                        }
                        Command.Cancel -> {
                            if (!isFinished) sendAbort()
                            complete("cancelled")
                            return@thread
                        }
                    }
                }
            } catch (err: Exception) {
                complete("Home Assistant connection failed (${err.javaClass.simpleName})")
            }
        }
    }

    override fun write(samples: ShortArray, count: Int) {
        if (count <= 0) return
        val pcm = ByteArray(count * 2)
        for (i in 0 until count) {
            pcm[i * 2] = samples[i].toInt().toByte()
            pcm[i * 2 + 1] = (samples[i].toInt() shr 8).toByte()
        }
        queue.put(Command.Audio(pcm))
    }

    override fun end() {
        queue.put(Command.End)
    }

    override fun cancel() {
        queue.put(Command.Cancel)
    }

    override suspend fun awaitResult(): LiveVoiceResult =
        withTimeoutOrNull(replyTimeoutMs) { result.await() } ?: run {
            complete("Home Assistant did not answer in time")
            result.await()
        }

    fun appendReplyAudio(bytes: ByteArray) {
        synchronized(replyAudio) {
            if (replyAudio.size() + bytes.size <= MAX_REPLY_BYTES) replyAudio.write(bytes)
        }
    }

    fun complete(error: String? = null) {
        val done = result.complete(
            LiveVoiceResult(
                accepted = accepted,
                transcript = transcript,
                replyText = replyText,
                replyPcm16Le = synchronized(replyAudio) { replyAudio.toByteArray() },
                replySampleRateHz = replyRateHz,
                replyChannels = replyChannels,
                replyMediaUrl = mediaUrl,
                continueConversation = continueConversation,
                error = error
            )
        )
        if (done) onFinished()
    }

    private companion object {
        const val MAX_REPLY_BYTES = 8 * 1024 * 1024
    }
}
