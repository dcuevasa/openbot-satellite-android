package ai.openbot.satellite.feature.voice

import ai.openbot.satellite.core.contracts.BackendProtocol
import ai.openbot.satellite.core.contracts.TtsProvider
import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

enum class TtsEngineState {
    INITIALIZING,
    READY,
    UNAVAILABLE_FALLBACK
}

/**
 * Offline Android `TextToSpeech` provider (`:core:contracts.TtsProvider`).
 *
 * Configures `USAGE_ASSISTANT` + `CONTENT_TYPE_SPEECH` + `ALLOW_CAPTURE_BY_NONE`
 * (`minSdk 29+`) for playback privacy and silence-mode audibility.
 * If no system TTS engine service is installed/enabled on the device, degrades
 * gracefully to [TtsEngineState.UNAVAILABLE_FALLBACK] with clean caption timing
 * and synthesized 16 kHz confirmation PCM instead of throwing or hanging.
 */
class AndroidTtsProvider(context: Context) : TtsProvider {

    override val providerId: String = "android_tts"
    override val protocol: BackendProtocol = BackendProtocol.ON_DEVICE

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val synthLatches = ConcurrentHashMap<String, CountDownLatch>()
    private val activeSpeakCallbacks = ConcurrentHashMap<String, () -> Unit>()

    private var tts: TextToSpeech? = null
    private var fallbackFinishRunnable: Runnable? = null

    @Volatile
    var engineState: TtsEngineState = TtsEngineState.INITIALIZING
        private set

    val isSystemTtsReady: Boolean
        get() = engineState == TtsEngineState.READY

    fun initialize() {
        mainHandler.post {
            if (tts != null) return@post
            runCatching {
                val created = TextToSpeech(appContext) { status ->
                    handleInitStatus(status)
                }
                tts = created
                val engines = runCatching { created.engines }.getOrDefault(emptyList())
                if (engines.isEmpty()) {
                    engineState = TtsEngineState.UNAVAILABLE_FALLBACK
                    Log.w(TAG, "No Android TTS_SERVICE engines available; using offline caption/tone fallback.")
                }
            }.onFailure { err ->
                engineState = TtsEngineState.UNAVAILABLE_FALLBACK
                Log.w(TAG, "TextToSpeech init failed; using fallback: ${err.message}")
            }
        }
    }

    private fun handleInitStatus(status: Int) {
        val instance = tts ?: run {
            engineState = TtsEngineState.UNAVAILABLE_FALLBACK
            return
        }
        val engines = runCatching { instance.engines }.getOrDefault(emptyList())
        if (status != TextToSpeech.SUCCESS || engines.isEmpty()) {
            engineState = TtsEngineState.UNAVAILABLE_FALLBACK
            Log.w(TAG, "TextToSpeech unavailable (status=$status, engines=${engines.size}); using fallback.")
            return
        }

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
            .build()
        instance.setAudioAttributes(attrs)
        instance.setOnUtteranceProgressListener(
            object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit

                override fun onDone(utteranceId: String?) {
                    utteranceId ?: return
                    synthLatches.remove(utteranceId)?.countDown()
                    activeSpeakCallbacks.remove(utteranceId)?.let { cb ->
                        mainHandler.post(cb)
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    utteranceId ?: return
                    synthLatches.remove(utteranceId)?.countDown()
                    activeSpeakCallbacks.remove(utteranceId)?.let { cb ->
                        mainHandler.post(cb)
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    utteranceId ?: return
                    synthLatches.remove(utteranceId)?.countDown()
                    activeSpeakCallbacks.remove(utteranceId)?.let { cb ->
                        mainHandler.post(cb)
                    }
                }
            }
        )
        engineState = TtsEngineState.READY
        Log.i(TAG, "Android TextToSpeech ready with engine=${instance.defaultEngine}")
    }

    override suspend fun synthesizePcm(text: String, voiceId: String?): ByteArray {
        val instance = tts
        if (engineState == TtsEngineState.READY && instance != null && text.isNotBlank()) {
            val id = UUID.randomUUID().toString()
            val tmpWav = File(appContext.cacheDir, "orbit_tts_$id.wav")
            val latch = CountDownLatch(1)
            synthLatches[id] = latch
            val rc = runCatching {
                instance.synthesizeToFile(text, Bundle(), tmpWav, id)
            }.getOrDefault(TextToSpeech.ERROR)
            if (rc == TextToSpeech.SUCCESS) {
                latch.await(SYNTH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                val bytes = runCatching {
                    if (tmpWav.exists() && tmpWav.length() > 44L) {
                        stripWavHeader(tmpWav.readBytes())
                    } else {
                        null
                    }
                }.getOrNull()
                runCatching { tmpWav.delete() }
                synthLatches.remove(id)
                if (bytes != null && bytes.isNotEmpty()) {
                    return bytes
                }
            } else {
                synthLatches.remove(id)
                runCatching { tmpWav.delete() }
            }
        }
        return synthesizeFallbackTonePcm16k()
    }

    fun speakAsync(text: String, onFinished: () -> Unit) {
        stop()
        val instance = tts
        if (engineState == TtsEngineState.READY && instance != null && text.isNotBlank()) {
            val id = UUID.randomUUID().toString()
            activeSpeakCallbacks[id] = onFinished
            val rc = runCatching {
                instance.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
            }.getOrDefault(TextToSpeech.ERROR)
            if (rc == TextToSpeech.SUCCESS) {
                val timeoutMs = (3_500L + text.length * 90L).coerceIn(4_000L, 12_000L)
                val safety = Runnable {
                    activeSpeakCallbacks.remove(id)?.invoke()
                }
                fallbackFinishRunnable = safety
                mainHandler.postDelayed(safety, timeoutMs)
                return
            }
            activeSpeakCallbacks.remove(id)
        }

        // Fallback caption-paced window when ROM omits a TTS engine.
        val holdMs = (1_800L + text.length * 28L).coerceIn(2_000L, 4_200L)
        val finish = Runnable {
            fallbackFinishRunnable = null
            onFinished()
        }
        fallbackFinishRunnable = finish
        mainHandler.postDelayed(finish, holdMs)
    }

    fun stop() {
        fallbackFinishRunnable?.let { mainHandler.removeCallbacks(it) }
        fallbackFinishRunnable = null
        activeSpeakCallbacks.clear()
        runCatching { tts?.stop() }
    }

    fun release() {
        stop()
        synthLatches.values.forEach { it.countDown() }
        synthLatches.clear()
        val instance = tts
        tts = null
        engineState = TtsEngineState.UNAVAILABLE_FALLBACK
        runCatching { instance?.shutdown() }
    }

    companion object {
        private const val TAG = "AndroidTtsProvider"
        private const val SYNTH_TIMEOUT_MS = 6_000L

        internal fun stripWavHeader(wavBytes: ByteArray): ByteArray {
            if (wavBytes.size <= 44) return ByteArray(0)
            return wavBytes.copyOfRange(44, wavBytes.size)
        }

        internal fun synthesizeFallbackTonePcm16k(sampleRateHz: Int = 16_000): ByteArray {
            val totalSamples = (sampleRateHz * 0.28f).roundToInt()
            val out = ByteBuffer.allocate(totalSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until totalSamples) {
                val t = i.toFloat() / sampleRateHz.toFloat()
                val freq = if (t < 0.12f) 523.25f else 659.25f
                val localT = if (t < 0.12f) t else (t - 0.12f)
                val env = (1f - exp(-localT * 110f)) * exp(-localT * 18f)
                val sample = (sin(2.0 * PI * freq * t) * 0.30 * env * Short.MAX_VALUE)
                    .roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
                out.putShort(sample)
            }
            return out.array()
        }
    }
}
