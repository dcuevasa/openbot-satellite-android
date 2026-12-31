package ai.openbot.satellite.feature.voice

import ai.openbot.satellite.core.contracts.BundledWakeWord
import ai.openbot.satellite.core.contracts.SttProvider
import ai.openbot.satellite.core.contracts.TtsProvider
import ai.openbot.satellite.core.contracts.VadEngine
import ai.openbot.satellite.core.contracts.WakeWordEngine
import android.content.Context

/**
 * Registry contract for on-device audio engines (all Apache-2.0 / BSD-3-Clause):
 * - microWakeWord v2 (LiteRT INT8): default "Okay Nabu" + 1-tap "Hey Jarvis" + v2 vad.tflite speech gate
 *   (Alexa/Echo/Google/Siri strictly excluded from bundling)
 * - TensorFlow Lite Micro Frontend + KissFFT (native zero-GC JNI `liborbit_microfrontend.so`)
 * - Android TextToSpeech offline provider (with caption/PCM fallback when no TTS engine is installed)
 */
interface LocalVoiceEngineRegistry {
    fun availableWakeWordEngines(): List<WakeWordEngine>
    fun availableVadEngines(): List<VadEngine>
    fun availableSttProviders(): List<SttProvider>
    fun availableTtsProviders(): List<TtsProvider>
}

class DefaultLocalVoiceEngineRegistry(
    context: Context
) : LocalVoiceEngineRegistry {
    private val appContext = context.applicationContext
    private val assets = appContext.assets
    private val sharedVad = MicroVadEngine(assets = assets)
    private val ttsProvider = AndroidTtsProvider(appContext)

    override fun availableWakeWordEngines(): List<WakeWordEngine> = listOf(
        MicroWakeWordEngine(BundledWakeWord.OKAY_NABU, assets = assets, vadEngine = sharedVad),
        MicroWakeWordEngine(BundledWakeWord.HEY_JARVIS, assets = assets, vadEngine = sharedVad)
    )

    override fun availableVadEngines(): List<VadEngine> = listOf(sharedVad)

    override fun availableSttProviders(): List<SttProvider> = emptyList()

    override fun availableTtsProviders(): List<TtsProvider> = listOf(ttsProvider)
}
