package ai.openbot.satellite.feature.voice

import ai.openbot.satellite.core.contracts.SttProvider
import ai.openbot.satellite.core.contracts.TtsProvider
import ai.openbot.satellite.core.contracts.VadEngine
import ai.openbot.satellite.core.contracts.WakeWordEngine

/**
 * Registry contract for on-device audio engines (all Apache-2.0 compatible):
 * - microWakeWord (LiteRT INT8 TFLite) for ultra-low RAM devices
 * - sherpa-onnx (open-vocab Zipformer KWS, Silero VAD, local STT/TTS)
 * - Android TextToSpeech offline fallback
 *
 * Concrete JNI/LiteRT adapters land in Milestones M3–M4.
 */
interface LocalVoiceEngineRegistry {
    fun availableWakeWordEngines(): List<WakeWordEngine>
    fun availableVadEngines(): List<VadEngine>
    fun availableSttProviders(): List<SttProvider>
    fun availableTtsProviders(): List<TtsProvider>
}
