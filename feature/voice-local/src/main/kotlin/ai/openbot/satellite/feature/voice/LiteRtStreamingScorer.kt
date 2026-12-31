package ai.openbot.satellite.feature.voice

import android.content.res.AssetManager
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Zero-GC JNI wrapper over TensorFlow Lite Micro Frontend (`liborbit_microfrontend.so`).
 *
 * Lazily loads the native library on first instantiation so host JVM unit tests
 * never trigger native loading.
 */
class NativeMicroFrontend(
    sampleRateHz: Int = PcmPreRollRingBuffer.SAMPLE_RATE_HZ,
    stepSizeMs: Int = DEFAULT_STEP_SIZE_MS
) : AudioFeatureFrontend {

    override val featureSize: Int = FEATURE_SIZE

    private var nativeHandle: Long = 0L

    init {
        require(sampleRateHz > 0) { "sampleRateHz must be positive." }
        require(stepSizeMs > 0) { "stepSizeMs must be positive." }
        ensureLoaded()
        nativeHandle = nativeCreate(sampleRateHz, stepSizeMs)
        check(nativeHandle != 0L) { "Failed to initialize native OrbitMicroFrontend." }
    }

    override fun processPcm16k(
        samples: ShortArray,
        offset: Int,
        count: Int,
        outFeatures: FloatArray,
        maxFrames: Int
    ): Int {
        if (nativeHandle == 0L || count <= 0 || maxFrames <= 0) return 0
        return nativeProcessPcm16(nativeHandle, samples, offset, count, outFeatures, maxFrames)
    }

    override fun reset() {
        if (nativeHandle != 0L) {
            nativeReset(nativeHandle)
        }
    }

    override fun close() {
        if (nativeHandle != 0L) {
            nativeDestroy(nativeHandle)
            nativeHandle = 0L
        }
    }

    companion object {
        const val FEATURE_SIZE: Int = 40
        const val DEFAULT_STEP_SIZE_MS: Int = 10

        private val loaded: Boolean by lazy {
            System.loadLibrary("orbit_microfrontend")
            Log.i("NativeMicroFrontend", "Loaded liborbit_microfrontend.so")
            true
        }

        private fun ensureLoaded() {
            check(loaded)
        }

        @JvmStatic
        private external fun nativeCreate(sampleRateHz: Int, stepSizeMs: Int): Long

        @JvmStatic
        private external fun nativeProcessPcm16(
            handle: Long,
            pcm: ShortArray,
            offset: Int,
            count: Int,
            outFeatures: FloatArray,
            maxFrames: Int
        ): Int

        @JvmStatic
        private external fun nativeReset(handle: Long)

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}

/**
 * LiteRT INT8 streaming scorer for `microWakeWord` v2 `.tflite` models
 * (`okay_nabu`, `hey_jarvis`, and `vad`).
 *
 * Pre-allocates direct input/output [ByteBuffer]s once to keep steady-state
 * 100 Hz streaming inference allocation-free.
 */
class LiteRtStreamingScorer(
    override val modelId: String,
    modelBuffer: ByteBuffer,
    numThreads: Int = 1
) : StreamingFeatureScorer {

    private val interpreter: Interpreter
    override val stride: Int
    private val featureWidth: Int
    private val inputDataType: DataType
    private val inputScale: Float
    private val inputZeroPoint: Int
    private val outputDataType: DataType
    private val outputScale: Float
    private val outputZeroPoint: Int

    private val inputBuffer: ByteBuffer
    private val outputBuffer: ByteBuffer
    private var bufferedFrames: Int = 0
    private var closed: Boolean = false

    init {
        val options = Interpreter.Options().setNumThreads(numThreads)
        interpreter = Interpreter(modelBuffer, options)
        interpreter.allocateTensors()

        val inputTensor = interpreter.getInputTensor(0)
        val inputShape = inputTensor.shape()
        require(inputShape.size == 3 && inputShape[0] == 1) {
            "Expected input tensor shape [1, stride, features] for $modelId, got ${inputShape.contentToString()}"
        }
        stride = inputShape[1]
        featureWidth = inputShape[2]
        inputDataType = inputTensor.dataType()
        val inQuant = inputTensor.quantizationParams()
        inputScale = if (inQuant.scale > 0f) inQuant.scale else 1f
        inputZeroPoint = inQuant.zeroPoint

        val outputTensor = interpreter.getOutputTensor(0)
        outputDataType = outputTensor.dataType()
        val outQuant = outputTensor.quantizationParams()
        outputScale = if (outQuant.scale > 0f) outQuant.scale else 1f
        outputZeroPoint = outQuant.zeroPoint

        inputBuffer = ByteBuffer.allocateDirect(stride * featureWidth * inputDataType.byteSize())
            .order(ByteOrder.nativeOrder())
        outputBuffer = ByteBuffer.allocateDirect(outputTensor.numBytes())
            .order(ByteOrder.nativeOrder())

        Log.i(
            TAG,
            "Loaded LiteRT model '$modelId' shape=${inputShape.contentToString()} in=$inputDataType(scale=$inputScale,zp=$inputZeroPoint) out=$outputDataType(scale=$outputScale,zp=$outputZeroPoint)"
        )
    }

    override fun scoreFeatureFrame(features: FloatArray, frameOffset: Int): Float? {
        if (closed) return null
        if (frameOffset < 0 || frameOffset + featureWidth > features.size) return null

        when (inputDataType) {
            DataType.INT8 -> {
                for (i in 0 until featureWidth) {
                    inputBuffer.put(QuantizationMath.quantizeToInt8(features[frameOffset + i], inputScale, inputZeroPoint))
                }
            }
            DataType.UINT8 -> {
                for (i in 0 until featureWidth) {
                    inputBuffer.put(QuantizationMath.quantizeToUint8(features[frameOffset + i], inputScale, inputZeroPoint))
                }
            }
            DataType.FLOAT32 -> {
                for (i in 0 until featureWidth) {
                    inputBuffer.putFloat(features[frameOffset + i])
                }
            }
            else -> error("Unsupported LiteRT input tensor type: $inputDataType")
        }

        bufferedFrames++
        if (bufferedFrames < stride) {
            return null
        }

        inputBuffer.flip()
        outputBuffer.clear()
        interpreter.run(inputBuffer, outputBuffer)
        inputBuffer.clear()
        bufferedFrames = 0

        outputBuffer.rewind()
        return when (outputDataType) {
            DataType.UINT8 -> QuantizationMath.dequantizeUint8(outputBuffer.get(), outputScale, outputZeroPoint)
            DataType.INT8 -> QuantizationMath.dequantizeInt8(outputBuffer.get(), outputScale, outputZeroPoint)
            DataType.FLOAT32 -> outputBuffer.getFloat().coerceIn(0f, 1f)
            else -> 0f
        }
    }

    override fun reset() {
        bufferedFrames = 0
        inputBuffer.clear()
        outputBuffer.clear()
        if (!closed) {
            runCatching { interpreter.resetVariableTensors() }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { interpreter.close() }
    }

    companion object {
        private const val TAG = "LiteRtStreamingScorer"

        fun loadAssetManifest(assets: AssetManager, manifestPath: String): MicroWakeWordManifest {
            val raw = assets.open(manifestPath).bufferedReader().use { it.readText() }
            return MicroWakeWordManifest.parse(raw)
        }

        fun loadAssetModelBuffer(assets: AssetManager, modelAssetPath: String): ByteBuffer {
            return runCatching {
                assets.openFd(modelAssetPath).use { fd ->
                    FileInputStream(fd.fileDescriptor).use { stream ->
                        stream.channel.map(
                            FileChannel.MapMode.READ_ONLY,
                            fd.startOffset,
                            fd.declaredLength
                        ).apply {
                            order(ByteOrder.nativeOrder())
                        }
                    }
                }
            }.getOrElse {
                val bytes = assets.open(modelAssetPath).use { it.readBytes() }
                ByteBuffer.allocateDirect(bytes.size).apply {
                    order(ByteOrder.nativeOrder())
                    put(bytes)
                    flip()
                }
            }
        }
    }
}
