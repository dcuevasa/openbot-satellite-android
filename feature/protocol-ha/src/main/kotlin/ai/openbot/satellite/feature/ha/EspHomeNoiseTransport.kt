package ai.openbot.satellite.feature.ha

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.math.ec.rfc7748.X25519
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.modes.ChaCha20Poly1305 as BcChaCha20Poly1305

/**
 * X25519 (RFC 7748) backed by Bouncy Castle's constant-time implementation; JCA X25519
 * is unavailable on Android 10 / API 29.
 */
object Curve25519 {
    fun generatePrivateKey(random: SecureRandom = SecureRandom()): ByteArray =
        ByteArray(X25519.SCALAR_SIZE).also { X25519.generatePrivateKey(random, it) }

    fun publicFromPrivate(privateKey: ByteArray): ByteArray =
        ByteArray(X25519.POINT_SIZE).also { X25519.generatePublicKey(privateKey, 0, it, 0) }

    fun computeSharedSecret(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        require(privateKey.size == X25519.SCALAR_SIZE && peerPublicKey.size == X25519.POINT_SIZE) {
            "X25519 inputs must be 32 bytes."
        }
        val shared = ByteArray(X25519.POINT_SIZE)
        if (!X25519.calculateAgreement(privateKey, 0, peerPublicKey, 0, shared, 0)) {
            throw SecurityException("Rejected low-order X25519 shared secret.")
        }
        return shared
    }
}

/**
 * ChaCha20-Poly1305 AEAD (RFC 8439) backed by Bouncy Castle.
 */
object ChaCha20Poly1305 {
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16

    fun encrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray =
        process(true, key, nonce, aad, plaintext)

    fun decrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, ciphertextAndTag: ByteArray): ByteArray =
        try {
            process(false, key, nonce, aad, ciphertextAndTag)
        } catch (err: InvalidCipherTextException) {
            throw SecurityException("ChaCha20-Poly1305 authentication failed.", err)
        }

    internal fun noiseNonce(counter: Long): ByteArray =
        ByteBuffer.allocate(NONCE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0)
            .putLong(counter)
            .array()

    private fun process(
        encrypting: Boolean,
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        input: ByteArray
    ): ByteArray {
        require(key.size == KEY_BYTES) { "ChaCha20-Poly1305 key must be 32 bytes." }
        require(nonce.size == NONCE_BYTES) { "ChaCha20-Poly1305 nonce must be 12 bytes." }
        val cipher = BcChaCha20Poly1305()
        cipher.init(encrypting, AEADParameters(KeyParameter(key), TAG_BYTES * 8, nonce, aad))
        val out = ByteArray(cipher.getOutputSize(input.size))
        var length = cipher.processBytes(input, 0, input.size, out, 0)
        length += cipher.doFinal(out, length)
        return if (length == out.size) out else out.copyOf(length)
    }
}

/**
 * Stateful Noise transport cipher (ChaCha20-Poly1305 with auto-incrementing 64-bit LE nonce).
 */
class NoiseCipherState(private var key: ByteArray? = null) {
    private var nonce: Long = 0L

    fun hasKey(): Boolean = key != null

    fun initializeKey(newKey: ByteArray) {
        require(newKey.size == 32) { "Noise cipher key must be 32 bytes." }
        key = newKey.copyOf()
        nonce = 0L
    }

    fun encryptWithAd(ad: ByteArray, plaintext: ByteArray): ByteArray {
        val k = key ?: return plaintext.copyOf()
        val ct = ChaCha20Poly1305.encrypt(k, ChaCha20Poly1305.noiseNonce(nonce), ad, plaintext)
        nonce++
        return ct
    }

    fun decryptWithAd(ad: ByteArray, ciphertext: ByteArray): ByteArray {
        val k = key ?: return ciphertext.copyOf()
        val pt = ChaCha20Poly1305.decrypt(k, ChaCha20Poly1305.noiseNonce(nonce), ad, ciphertext)
        nonce++
        return pt
    }

    fun encryptPacket(plaintext: ByteArray): ByteArray = encryptWithAd(EMPTY_BYTES, plaintext)
    fun decryptPacket(ciphertext: ByteArray): ByteArray = decryptWithAd(EMPTY_BYTES, ciphertext)

    companion object {
        private val EMPTY_BYTES = ByteArray(0)
    }
}

data class NoiseTransportPair(
    val encryptCipher: NoiseCipherState,
    val decryptCipher: NoiseCipherState
)

/**
 * Implements `Noise_NNpsk0_25519_ChaChaPoly_SHA256` per Noise Protocol Framework Rev. 34 §9.2
 * and ESPHome Native API (`prologue = "NoiseAPIInit\x00\x00"`).
 */
class NoiseNNpsk0Handshake(
    private val role: Role,
    private val psk32: ByteArray,
    prologue: ByteArray = ESPHOME_PROLOGUE,
    private val random: SecureRandom = SecureRandom()
) {
    enum class Role { INITIATOR, RESPONDER }

    private var h: ByteArray
    private var ck: ByteArray
    private val cipherState = NoiseCipherState()
    private var localEphPriv: ByteArray? = null
    private var localEphPub: ByteArray? = null
    private var remoteEphPub: ByteArray? = null
    private var step: Int = 0

    init {
        require(psk32.size == 32) { "Noise PSK must be exactly 32 bytes." }
        val protoBytes = PROTOCOL_NAME.toByteArray(Charsets.US_ASCII)
        h = if (protoBytes.size <= 32) {
            ByteArray(32).also { System.arraycopy(protoBytes, 0, it, 0, protoBytes.size) }
        } else {
            sha256(protoBytes)
        }
        ck = h.copyOf()
        mixHash(prologue)
    }

    fun writeMessage(payload: ByteArray = ByteArray(0)): Pair<ByteArray, NoiseTransportPair?> {
        val out = ByteArrayOutputStream()
        return when (role) {
            Role.INITIATOR -> {
                check(step == 0) { "Initiator writeMessage called out of sequence (step=$step)." }
                // -> psk, e
                mixKeyAndHash(psk32)
                val priv = Curve25519.generatePrivateKey(random)
                val pub = Curve25519.publicFromPrivate(priv)
                localEphPriv = priv
                localEphPub = pub
                out.write(pub)
                mixHash(pub)
                mixKey(pub) // Noise Rev 34 §9.2 PSK modifier mixes ephemeral public key into ck.
                out.write(encryptAndHash(payload))
                step = 1
                out.toByteArray() to null
            }
            Role.RESPONDER -> {
                check(step == 1) { "Responder writeMessage called out of sequence (step=$step)." }
                // <- e, ee
                val priv = Curve25519.generatePrivateKey(random)
                val pub = Curve25519.publicFromPrivate(priv)
                localEphPriv = priv
                localEphPub = pub
                val peerPub = remoteEphPub ?: error("Missing initiator ephemeral public key.")
                out.write(pub)
                mixHash(pub)
                mixKey(pub)
                val shared = Curve25519.computeSharedSecret(priv, peerPub)
                mixKey(shared)
                out.write(encryptAndHash(payload))
                step = 2
                out.toByteArray() to split()
            }
        }
    }

    fun readMessage(message: ByteArray): Pair<ByteArray, NoiseTransportPair?> {
        return when (role) {
            Role.RESPONDER -> {
                check(step == 0) { "Responder readMessage called out of sequence (step=$step)." }
                if (message.size < 32) {
                    throw SecurityException("Noise handshake message 1 truncated.")
                }
                // -> psk, e
                mixKeyAndHash(psk32)
                val peerPub = message.copyOfRange(0, 32)
                remoteEphPub = peerPub
                mixHash(peerPub)
                mixKey(peerPub)
                val ct = message.copyOfRange(32, message.size)
                val pt = decryptAndHash(ct)
                step = 1
                pt to null
            }
            Role.INITIATOR -> {
                check(step == 1) { "Initiator readMessage called out of sequence (step=$step)." }
                if (message.size < 32) {
                    throw SecurityException("Noise handshake message 2 truncated.")
                }
                // <- e, ee
                val peerPub = message.copyOfRange(0, 32)
                remoteEphPub = peerPub
                mixHash(peerPub)
                mixKey(peerPub)
                val priv = localEphPriv ?: error("Missing initiator ephemeral private key.")
                val shared = Curve25519.computeSharedSecret(priv, peerPub)
                mixKey(shared)
                val ct = message.copyOfRange(32, message.size)
                val pt = decryptAndHash(ct)
                step = 2
                pt to split()
            }
        }
    }

    private fun mixHash(data: ByteArray) {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(h)
        md.update(data)
        h = md.digest()
    }

    private fun mixKey(inputKeyMaterial: ByteArray) {
        val (newCk, tempK) = hkdf2(ck, inputKeyMaterial)
        ck = newCk
        cipherState.initializeKey(tempK)
    }

    private fun mixKeyAndHash(inputKeyMaterial: ByteArray) {
        val (newCk, tempH, tempK) = hkdf3(ck, inputKeyMaterial)
        ck = newCk
        mixHash(tempH)
        cipherState.initializeKey(tempK)
    }

    private fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val ct = cipherState.encryptWithAd(h, plaintext)
        mixHash(ct)
        return ct
    }

    private fun decryptAndHash(ciphertext: ByteArray): ByteArray {
        val pt = cipherState.decryptWithAd(h, ciphertext)
        mixHash(ciphertext)
        return pt
    }

    private fun split(): NoiseTransportPair {
        val (k1, k2) = hkdf2(ck, ByteArray(0))
        val c1 = NoiseCipherState().apply { initializeKey(k1) }
        val c2 = NoiseCipherState().apply { initializeKey(k2) }
        return if (role == Role.INITIATOR) {
            NoiseTransportPair(encryptCipher = c1, decryptCipher = c2)
        } else {
            NoiseTransportPair(encryptCipher = c2, decryptCipher = c1)
        }
    }

    companion object {
        const val PROTOCOL_NAME = "Noise_NNpsk0_25519_ChaChaPoly_SHA256"
        val ESPHOME_PROLOGUE: ByteArray = "NoiseAPIInit\u0000\u0000".toByteArray(Charsets.US_ASCII)

        fun decodeNoisePsk(base64Psk: String?): ByteArray {
            val cleaned = base64Psk?.filterNot { it.isWhitespace() }.orEmpty()
            if (cleaned.isEmpty()) {
                throw IllegalArgumentException("Noise PSK is empty.")
            }
            val decoded = try {
                Base64.getDecoder().decode(cleaned)
            } catch (err: IllegalArgumentException) {
                throw IllegalArgumentException("Malformed Base64 Noise PSK.", err)
            }
            if (decoded.size != 32) {
                throw IllegalArgumentException("Noise PSK must decode to 32 bytes (got ${decoded.size}).")
            }
            return decoded
        }

        fun generateNoisePskBase64(random: SecureRandom = SecureRandom()): String {
            val key = ByteArray(32)
            random.nextBytes(key)
            return Base64.getEncoder().encodeToString(key)
        }

        private fun sha256(data: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(data)

        private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        private fun hkdf2(chainingKey: ByteArray, ikm: ByteArray): Pair<ByteArray, ByteArray> {
            val tempKey = hmacSha256(chainingKey, ikm)
            val out1 = hmacSha256(tempKey, byteArrayOf(0x01))
            val out2 = hmacSha256(tempKey, out1 + byteArrayOf(0x02))
            return out1 to out2
        }

        private fun hkdf3(chainingKey: ByteArray, ikm: ByteArray): Triple<ByteArray, ByteArray, ByteArray> {
            val tempKey = hmacSha256(chainingKey, ikm)
            val out1 = hmacSha256(tempKey, byteArrayOf(0x01))
            val out2 = hmacSha256(tempKey, out1 + byteArrayOf(0x02))
            val out3 = hmacSha256(tempKey, out2 + byteArrayOf(0x03))
            return Triple(out1, out2, out3)
        }
    }
}

data class EspHomeRawFrame(
    val indicator: Int,
    val body: ByteArray
)

data class EspHomePacket(
    val messageType: Int,
    val payload: ByteArray
)

/**
 * Low-level ESPHome Native API wire codec supporting both:
 * - Noise encrypted frames (`0x01 || len_be16 || body`)
 * - Plaintext protobuf frames (`0x00 || varint(len) || varint(type) || payload`)
 */
object EspHomeFrameCodec {
    const val PREAMBLE_PLAINTEXT = 0x00
    const val PREAMBLE_NOISE = 0x01
    const val NOISE_PROTO_ID = 0x01
    private const val MAX_PLAINTEXT_PAYLOAD = 0xFFFF
    const val HANDSHAKE_MAC_FAILURE_TEXT = "Handshake MAC failure"

    fun encodeNoiseFrame(body: ByteArray): ByteArray {
        require(body.size <= 0xFFFF) { "ESPHome Noise frame exceeds 65535 bytes." }
        val out = ByteArray(3 + body.size)
        out[0] = PREAMBLE_NOISE.toByte()
        out[1] = ((body.size ushr 8) and 0xFF).toByte()
        out[2] = (body.size and 0xFF).toByte()
        System.arraycopy(body, 0, out, 3, body.size)
        return out
    }

    fun encodeNoiseHelloServerBody(nodeName: String, macAddress: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(NOISE_PROTO_ID)
        out.write(nodeName.toByteArray(Charsets.UTF_8))
        out.write(0)
        out.write(macAddress.toByteArray(Charsets.UTF_8))
        out.write(0)
        return out.toByteArray()
    }

    fun encodeNoiseErrorBody(explanation: String = HANDSHAKE_MAC_FAILURE_TEXT): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x01)
        out.write(explanation.toByteArray(Charsets.UTF_8))
        return out.toByteArray()
    }

    fun encodeEncryptedPacket(cipher: NoiseCipherState, messageType: Int, protoBytes: ByteArray): ByteArray {
        val plain = ByteArray(4 + protoBytes.size)
        plain[0] = ((messageType ushr 8) and 0xFF).toByte()
        plain[1] = (messageType and 0xFF).toByte()
        plain[2] = ((protoBytes.size ushr 8) and 0xFF).toByte()
        plain[3] = (protoBytes.size and 0xFF).toByte()
        System.arraycopy(protoBytes, 0, plain, 4, protoBytes.size)
        return encodeNoiseFrame(cipher.encryptPacket(plain))
    }

    fun decodeEncryptedPacket(cipher: NoiseCipherState, encryptedBody: ByteArray): EspHomePacket {
        val plain = cipher.decryptPacket(encryptedBody)
        if (plain.size < 4) {
            throw IOException("Decrypted ESPHome packet too short (${plain.size} bytes).")
        }
        val type = ((plain[0].toInt() and 0xFF) shl 8) or (plain[1].toInt() and 0xFF)
        val len = ((plain[2].toInt() and 0xFF) shl 8) or (plain[3].toInt() and 0xFF)
        if (4 + len > plain.size) {
            throw IOException("Decrypted ESPHome packet length mismatch ($len vs ${plain.size - 4}).")
        }
        return EspHomePacket(type, plain.copyOfRange(4, 4 + len))
    }

    fun encodePlaintextPacket(messageType: Int, protoBytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(PREAMBLE_PLAINTEXT)
        writeVarInt(out, protoBytes.size)
        writeVarInt(out, messageType)
        out.write(protoBytes)
        return out.toByteArray()
    }

    fun readNoiseFrameBody(input: InputStream): ByteArray {
        val hi = input.read()
        val lo = input.read()
        if (hi < 0 || lo < 0) throw EOFException("Stream ended while reading Noise frame length.")
        val len = (hi shl 8) or lo
        return readExact(input, len)
    }

    fun readPlaintextPacket(input: InputStream): EspHomePacket {
        val len = readVarInt(input)
        val type = readVarInt(input)
        if (len !in 0..MAX_PLAINTEXT_PAYLOAD) throw IOException("ESPHome plaintext packet too large.")
        val payload = readExact(input, len)
        return EspHomePacket(type, payload)
    }

    fun readExact(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = input.read(buf, off, count - off)
            if (n < 0) throw EOFException("Unexpected EOF after $off/$count bytes.")
            off += n
        }
        return buf
    }

    fun writeVarInt(out: OutputStream, rawValue: Int) {
        var value = rawValue
        do {
            var b = value and 0x7F
            value = value ushr 7
            if (value != 0) b = b or 0x80
            out.write(b)
        } while (value != 0)
    }

    fun readVarInt(input: InputStream): Int {
        var result = 0
        var shift = 0
        while (shift < 35) {
            val b = input.read()
            if (b < 0) throw EOFException("EOF while reading VarInt.")
            result = result or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        throw IOException("VarInt exceeded 32 bits.")
    }
}
