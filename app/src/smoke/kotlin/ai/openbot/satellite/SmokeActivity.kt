package ai.openbot.satellite

import ai.openbot.satellite.core.contracts.BundledWakeWord
import ai.openbot.satellite.feature.ha.EspHomeFrameCodec
import ai.openbot.satellite.feature.ha.EspHomeNativeApiServer
import ai.openbot.satellite.feature.ha.NoiseNNpsk0Handshake
import ai.openbot.satellite.feature.ha.WyomingSatelliteServer
import ai.openbot.satellite.feature.ha.esphome.proto.HelloRequest
import ai.openbot.satellite.feature.voice.MicroVadEngine
import ai.openbot.satellite.feature.voice.MicroWakeWordEngine
import android.app.Activity
import android.os.Bundle
import android.util.Log
import java.net.InetAddress
import kotlin.concurrent.thread

/**
 * Self-test of the minified build: LiteRT and the native frontend, Noise, and protobuf. It then
 * leaves the ESPHome (16053) and Wyoming (16700) servers up for the host-side Python clients.
 */
class SmokeActivity : Activity() {
    private var espHome: EspHomeNativeApiServer? = null
    private var wyoming: WyomingSatelliteServer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val psk = intent.getStringExtra("psk") ?: return finish()
        thread {
            runCatching { selfTest(psk) }
                .onSuccess { Log.i(TAG, "PASS") }
                .onFailure { Log.e(TAG, "FAIL", it) }
        }
    }

    private fun selfTest(psk: String) {
        val vad = MicroVadEngine(assets).apply { initialize() }
        BundledWakeWord.entries.forEach { word ->
            MicroWakeWordEngine(word, assets, vad).initializeSync()
        }
        vad.isSpeechActive(ShortArray(16_000), 16_000)
        Log.i(TAG, "models and native frontend OK")

        val key = NoiseNNpsk0Handshake.decodeNoisePsk(psk)
        val client = NoiseNNpsk0Handshake(NoiseNNpsk0Handshake.Role.INITIATOR, key)
        val server = NoiseNNpsk0Handshake(NoiseNNpsk0Handshake.Role.RESPONDER, key)
        server.readMessage(client.writeMessage(ByteArray(0)).first)
        val (reply, serverPair) = server.writeMessage(ByteArray(0))
        val clientPair = client.readMessage(reply).second!!
        val hello = HelloRequest.newBuilder().setClientInfo("smoke").build()
        val frame = EspHomeFrameCodec.encodeEncryptedPacket(clientPair.encryptCipher, 1, hello.toByteArray())
        val packet = EspHomeFrameCodec.decodeEncryptedPacket(serverPair!!.decryptCipher, frame.copyOfRange(3, frame.size))
        check(HelloRequest.parseFrom(packet.payload).clientInfo == "smoke")
        Log.i(TAG, "noise and protobuf OK")

        espHome = EspHomeNativeApiServer().apply {
            start(16_053, "orbit-smoke", "Orbit Smoke", "Lab", "02:00:00:00:00:03", true, psk)
        }
        wyoming = WyomingSatelliteServer().apply {
            start(16_700, setOf(InetAddress.getByName("127.0.0.1")))
        }
    }

    override fun onDestroy() {
        espHome?.stop()
        wyoming?.stop()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "OrbitSmoke"
    }
}
