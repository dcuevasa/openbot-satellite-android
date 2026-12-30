package ai.openbot.satellite.feature.voice

import ai.openbot.satellite.core.contracts.SttProvider
import ai.openbot.satellite.core.contracts.TtsProvider
import ai.openbot.satellite.core.contracts.VadEngine
import ai.openbot.satellite.core.contracts.WakeWordEngine

/**
 * Registry contract for on-device audio engines (all Apache-2.0 compatible):
 * - microWakeWord v2 (LiteRT INT8): default "Okay Nabu" + 1-tap "Hey Jarvis" + v2 vad.tflite speech gate
 *   (Alexa/Echo/Google/Siri strictly excluded from bundling)
 * - sherpa-onnx (open-vocab Zipformer KWS, Silero VAD, local STT/TTS)
 * - Android TextToSpeech offline fallback
 *
 * Concrete JNI/LiteRT adapters land in Milestone M3.
 */
interface LocalVoiceEngineRegistry {
    fun availableWakeWordEngines(): List<WakeWordEngine>
    fun availableVadEngines(): List<VadEngine>
    fun availableSttProviders(): List<SttProvider>
    fun availableTtsProviders(): List<TtsProvider>
}
