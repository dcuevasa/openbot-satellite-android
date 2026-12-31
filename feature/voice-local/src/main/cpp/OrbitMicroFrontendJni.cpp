#include <jni.h>
#include <algorithm>
#include <cstdint>
#include <cstring>

extern "C" {
#include "tensorflow/lite/experimental/microfrontend/lib/frontend.h"
#include "tensorflow/lite/experimental/microfrontend/lib/frontend_util.h"
}

namespace {

constexpr size_t kFeatureSize = 40;
constexpr size_t kFeatureDurationMs = 30;
constexpr float kLowerBandLimitHz = 125.0f;
constexpr float kUpperBandLimitHz = 7500.0f;

constexpr int kNoiseReductionSmoothingBits = 10;
constexpr float kNoiseReductionEvenSmoothing = 0.025f;
constexpr float kNoiseReductionOddSmoothing = 0.06f;
constexpr float kNoiseReductionMinSignalRemaining = 0.05f;

constexpr float kPcanStrength = 0.95f;
constexpr float kPcanOffset = 80.0f;
constexpr int kPcanGainBits = 21;

constexpr int kLogScaleShift = 6;
// Matches OHF-Voice / ESPHome microWakeWord scaling: 10.0 / 256.0
constexpr float kFloat32Scale = 0.0390625f;

constexpr size_t kChunkSamples = 512;

struct OrbitFrontendHandle {
    FrontendState state{};
    bool initialized = false;
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_ai_openbot_satellite_feature_voice_NativeMicroFrontend_nativeCreate(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jint sampleRateHz,
    jint stepSizeMs
) {
    if (sampleRateHz <= 0 || stepSizeMs <= 0) {
        return 0L;
    }

    auto* handle = new OrbitFrontendHandle();
    FrontendConfig config{};
    FrontendFillConfigWithDefaults(&config);

    config.window.size_ms = kFeatureDurationMs;
    config.window.step_size_ms = static_cast<size_t>(stepSizeMs);

    config.filterbank.num_channels = kFeatureSize;
    config.filterbank.lower_band_limit = kLowerBandLimitHz;
    config.filterbank.upper_band_limit = kUpperBandLimitHz;

    config.noise_reduction.smoothing_bits = kNoiseReductionSmoothingBits;
    config.noise_reduction.even_smoothing = kNoiseReductionEvenSmoothing;
    config.noise_reduction.odd_smoothing = kNoiseReductionOddSmoothing;
    config.noise_reduction.min_signal_remaining = kNoiseReductionMinSignalRemaining;

    config.pcan_gain_control.enable_pcan = 1;
    config.pcan_gain_control.strength = kPcanStrength;
    config.pcan_gain_control.offset = kPcanOffset;
    config.pcan_gain_control.gain_bits = kPcanGainBits;

    config.log_scale.enable_log = 1;
    config.log_scale.scale_shift = kLogScaleShift;

    if (!FrontendPopulateState(&config, &handle->state, static_cast<int>(sampleRateHz))) {
        delete handle;
        return 0L;
    }

    handle->initialized = true;
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT jint JNICALL
Java_ai_openbot_satellite_feature_voice_NativeMicroFrontend_nativeProcessPcm16(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handlePtr,
    jshortArray pcm,
    jint offset,
    jint count,
    jfloatArray outFeatures,
    jint maxFrames
) {
    if (handlePtr == 0L || pcm == nullptr || outFeatures == nullptr || count <= 0 || maxFrames <= 0) {
        return 0;
    }
    auto* handle = reinterpret_cast<OrbitFrontendHandle*>(handlePtr);
    if (!handle->initialized) {
        return 0;
    }

    const jsize pcmLen = env->GetArrayLength(pcm);
    const jsize outLen = env->GetArrayLength(outFeatures);
    if (offset < 0 || offset + count > pcmLen) {
        return 0;
    }
    const jint capacityFrames = std::min(maxFrames, static_cast<jint>(outLen / static_cast<jsize>(kFeatureSize)));
    if (capacityFrames <= 0) {
        return 0;
    }

    int16_t pcmBuf[kChunkSamples];
    float frameBuf[kFeatureSize];

    jint remaining = count;
    jint readCursor = offset;
    jint framesProduced = 0;

    while (remaining > 0 && framesProduced < capacityFrames) {
        const jint toCopy = std::min(remaining, static_cast<jint>(kChunkSamples));
        env->GetShortArrayRegion(pcm, readCursor, toCopy, pcmBuf);

        size_t chunkConsumed = 0;
        while (chunkConsumed < static_cast<size_t>(toCopy) && framesProduced < capacityFrames) {
            size_t numSamplesRead = 0;
            const FrontendOutput output = FrontendProcessSamples(
                &handle->state,
                pcmBuf + chunkConsumed,
                static_cast<size_t>(toCopy) - chunkConsumed,
                &numSamplesRead
            );

            if (numSamplesRead == 0) {
                break;
            }
            chunkConsumed += numSamplesRead;

            if (output.values != nullptr && output.size > 0) {
                const size_t copyCount = std::min(kFeatureSize, output.size);
                for (size_t i = 0; i < copyCount; ++i) {
                    frameBuf[i] = static_cast<float>(output.values[i]) * kFloat32Scale;
                }
                if (copyCount < kFeatureSize) {
                    std::memset(frameBuf + copyCount, 0, (kFeatureSize - copyCount) * sizeof(float));
                }
                env->SetFloatArrayRegion(
                    outFeatures,
                    static_cast<jsize>(framesProduced * static_cast<jint>(kFeatureSize)),
                    static_cast<jsize>(kFeatureSize),
                    frameBuf
                );
                ++framesProduced;
            }
        }

        if (chunkConsumed == 0) {
            break;
        }
        readCursor += static_cast<jint>(chunkConsumed);
        remaining -= static_cast<jint>(chunkConsumed);
    }

    return framesProduced;
}

JNIEXPORT void JNICALL
Java_ai_openbot_satellite_feature_voice_NativeMicroFrontend_nativeReset(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong handlePtr
) {
    if (handlePtr == 0L) {
        return;
    }
    auto* handle = reinterpret_cast<OrbitFrontendHandle*>(handlePtr);
    if (handle->initialized) {
        FrontendReset(&handle->state);
    }
}

JNIEXPORT void JNICALL
Java_ai_openbot_satellite_feature_voice_NativeMicroFrontend_nativeDestroy(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong handlePtr
) {
    if (handlePtr == 0L) {
        return;
    }
    auto* handle = reinterpret_cast<OrbitFrontendHandle*>(handlePtr);
    if (handle->initialized) {
        FrontendFreeStateContents(&handle->state);
        handle->initialized = false;
    }
    delete handle;
}

} // extern "C"
