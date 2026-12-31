package ai.openbot.satellite.feature.openbot

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Interruptible `AudioTrack` player for remote TTS PCM16 clips.
 *
 * Uses [AudioAttributes.USAGE_ASSISTANT] + [AudioAttributes.CONTENT_TYPE_SPEECH] +
 * [AudioAttributes.ALLOW_CAPTURE_BY_NONE] (`minSdk 29+`) and streams in ~40 ms chunks
 * so tap-to-interrupt and wake barge-in halt playback immediately (`< 40 ms`).
 */
class RemotePcmAudioPlayer {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "orbit-remote-tts").apply { isDaemon = true }
    }
    private val playToken = AtomicLong(0L)
    private val stopFlag = AtomicBoolean(false)

    @Volatile
    private var activeTrack: AudioTrack? = null

    fun playAsync(clip: DecodedPcmClip, onFinished: () -> Unit) {
        stop()
        if (clip.pcm16Le.isEmpty()) {
            onFinished()
            return
        }
        val token = playToken.incrementAndGet()
        stopFlag.set(false)

        executor.execute {
            var track: AudioTrack? = null
            try {
                val channelMask = if (clip.channels >= 2) {
                    AudioFormat.CHANNEL_OUT_STEREO
                } else {
                    AudioFormat.CHANNEL_OUT_MONO
                }
                val sampleRate = clip.sampleRateHz.coerceIn(8_000, 48_000)
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    channelMask,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val frameBytes = clip.channels.coerceIn(1, 2) * 2
                val chunkBytes = ((sampleRate * 40) / 1000) * frameBytes
                val bufSize = maxOf(minBuf, chunkBytes * 2, 4_096)

                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                    .build()
                val format = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()

                track = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(bufSize)
                    .build()
                activeTrack = track
                track.play()

                var offset = 0
                val total = clip.pcm16Le.size
                while (offset < total && !stopFlag.get() && playToken.get() == token) {
                    val toWrite = minOf(chunkBytes, total - offset)
                    val written = track.write(clip.pcm16Le, offset, toWrite)
                    if (written <= 0) break
                    offset += written
                }
            } catch (err: Exception) {
                Log.w(TAG, "Remote AudioTrack playback error: ${err.message}")
            } finally {
                val finishedNormally = !stopFlag.get() && playToken.get() == token
                runCatching {
                    track?.pause()
                    track?.flush()
                    track?.stop()
                    track?.release()
                }
                if (activeTrack === track) {
                    activeTrack = null
                }
                if (finishedNormally) {
                    onFinished()
                }
            }
        }
    }

    fun stop() {
        stopFlag.set(true)
        playToken.incrementAndGet()
        val track = activeTrack
        if (track != null) {
            runCatching {
                track.pause()
                track.flush()
                track.stop()
            }
        }
    }

    fun release() {
        stop()
        executor.shutdownNow()
    }

    companion object {
        private const val TAG = "RemotePcmAudioPlayer"
    }
}
