package ai.openbot.satellite.onboarding

import android.content.Context
import android.graphics.Bitmap
import android.widget.FrameLayout
import android.widget.TextView
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.zxing.BinaryBitmap
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ResultMetadataType
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import ai.openbot.satellite.feature.openbot.PairingConfigParser
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.Executors

/** On-device QR decoding with ZXing core only. */
object QrDecoder {
    fun decode(source: LuminanceSource): String? = runCatching {
        val result = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)))
        val metadata = result.resultMetadata?.get(ResultMetadataType.BYTE_SEGMENTS) as? List<*>
        val segments = metadata?.let { values ->
            if (values.any { it !is ByteArray }) return null
            values.filterIsInstance<ByteArray>()
        }
        decodeQrPayload(result.text, segments)
    }.getOrNull()

    fun decode(bitmap: Bitmap): String? {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return decode(RGBLuminanceSource(bitmap.width, bitmap.height, pixels))
    }
}

internal fun decodeQrPayload(text: String, byteSegments: List<ByteArray>?): String? {
    val bytes = if (byteSegments != null) {
        val output = ByteArrayOutputStream()
        byteSegments.forEach { segment ->
            if (output.size() + segment.size > PairingConfigParser.MAX_QR_BYTES) return null
            output.write(segment)
        }
        output.toByteArray()
    } else {
        if (text.any { it.code > 0x7f }) return null
        text.toByteArray(Charsets.US_ASCII)
    }
    if (bytes.isEmpty() || bytes.size > PairingConfigParser.MAX_QR_BYTES) return null
    val decoded = runCatching {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }.getOrNull() ?: return null
    return decoded.takeIf { it == text }
}

/**
 * CameraX preview with a QR analyzer. The activity is a plain [android.app.Activity], so this view
 * is its own lifecycle owner: [start] opens the camera and [stop] releases it for good.
 */
class QrScannerView(context: Context, private val onText: (String) -> Unit) : FrameLayout(context), LifecycleOwner {
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry

    private val preview = PreviewView(context).apply { contentDescription = "Camera preview for the setup QR code" }
    private val worker = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var torchOn = false

    @Volatile
    private var delivered = false

    init {
        addView(preview, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(TextView(context).apply {
            text = "[     ]"
            textSize = 64f
            setTextColor(0x99FFFFFF.toInt())
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, android.view.Gravity.CENTER))
    }

    fun start(onError: () -> Unit) {
        registry.currentState = Lifecycle.State.RESUMED
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (registry.currentState == Lifecycle.State.DESTROYED) return@addListener
            runCatching {
                val cameras = future.get()
                provider = cameras
                val view = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { it.setAnalyzer(worker, ::analyze) }
                val selector = if (cameras.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    CameraSelector.DEFAULT_BACK_CAMERA
                } else {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                }
                camera = cameras.bindToLifecycle(this, selector, view, analysis)
            }.onFailure { onError() }
        }, context.mainExecutor)
    }

    fun toggleTorch() {
        torchOn = !torchOn
        camera?.cameraControl?.enableTorch(torchOn)
    }

    fun stop() {
        if (registry.currentState == Lifecycle.State.DESTROYED) return
        if (registry.currentState != Lifecycle.State.INITIALIZED) registry.currentState = Lifecycle.State.DESTROYED
        provider?.unbindAll()
        worker.shutdown()
    }

    private fun analyze(image: ImageProxy) {
        image.use {
            if (delivered) return
            val plane = it.planes[0]
            val data = ByteArray(plane.buffer.remaining()).also { bytes -> plane.buffer.get(bytes) }
            // The Y plane is padded to rowStride, which ZXing treats as the data width.
            val source = PlanarYUVLuminanceSource(
                data, plane.rowStride, it.height, 0, 0, it.width, it.height, false
            )
            val text = QrDecoder.decode(source) ?: return
            delivered = true
            post { onText(text) }
        }
    }
}
