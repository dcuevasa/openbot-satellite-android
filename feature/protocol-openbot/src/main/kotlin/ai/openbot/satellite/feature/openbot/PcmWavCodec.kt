package ai.openbot.satellite.feature.openbot

import java.nio.ByteBuffer
import java.nio.ByteOrder

data class DecodedPcmClip(
    val pcm16Le: ByteArray,
    val sampleRateHz: Int,
    val channels: Int
)

/**
 * Pure-Kotlin PCM <-> RIFF/WAVE encoder and defensive chunk-scanning decoder.
 */
object PcmWavCodec {

    fun encodePcm16MonoWav(pcm16Samples: ShortArray, sampleRateHz: Int = 16_000): ByteArray {
        val pcmBytes = ByteArray(pcm16Samples.size * 2)
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in pcm16Samples) {
            bb.putShort(sample)
        }
        return wrapRawPcm16Mono(pcmBytes, sampleRateHz)
    }

    fun encodePcm16LeBytesToWav(pcmOrWavBytes: ByteArray, sampleRateHz: Int = 16_000): ByteArray {
        if (isRiffWave(pcmOrWavBytes)) {
            return pcmOrWavBytes
        }
        return wrapRawPcm16Mono(pcmOrWavBytes, sampleRateHz)
    }

    fun isRiffWave(bytes: ByteArray): Boolean =
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'A'.code.toByte() &&
            bytes[10] == 'V'.code.toByte() &&
            bytes[11] == 'E'.code.toByte()

    private fun wrapRawPcm16Mono(pcmBytes: ByteArray, sampleRateHz: Int): ByteArray {
        val dataBytes = pcmBytes.size
        val byteRate = sampleRateHz * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataBytes)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM fmt chunk length
        header.putShort(1) // AudioFormat = PCM
        header.putShort(1) // NumChannels = Mono
        header.putInt(sampleRateHz)
        header.putInt(byteRate)
        header.putShort(2) // BlockAlign
        header.putShort(16) // BitsPerSample
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataBytes)

        val out = ByteArray(44 + dataBytes)
        System.arraycopy(header.array(), 0, out, 0, 44)
        System.arraycopy(pcmBytes, 0, out, 44, dataBytes)
        return out
    }

    /**
     * Parses a RIFF/WAVE payload (tolerating `LIST`, `fact`, `JUNK`, or odd-padded chunks)
     * or treats non-RIFF payloads as raw 16-bit LE mono PCM when appropriate.
     */
    fun decodeWavOrPcm(
        bytes: ByteArray,
        contentType: String? = null,
        defaultSampleRateHz: Int = 24_000
    ): DecodedPcmClip {
        if (bytes.isEmpty()) {
            return DecodedPcmClip(ByteArray(0), defaultSampleRateHz, 1)
        }
        if (!isRiffWave(bytes)) {
            val isPcm = contentType == null ||
                contentType.contains("pcm", ignoreCase = true) ||
                contentType.contains("octet-stream", ignoreCase = true) ||
                contentType.contains("wav", ignoreCase = true)
            require(isPcm) { "Unsupported audio content-type: $contentType" }
            return DecodedPcmClip(bytes, defaultSampleRateHz, 1)
        }

        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var channels = 1
        var sampleRate = defaultSampleRateHz
        var bitsPerSample = 16
        var dataStart = -1
        var dataSize = 0

        while (offset + 8 <= bytes.size) {
            val chunkId = String(bytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(offset + 4)
            if (chunkSize < 0) break
            val payloadStart = offset + 8
            when (chunkId) {
                "fmt " -> if (chunkSize >= 16 && payloadStart + 16 <= bytes.size) {
                    val audioFormat = bb.getShort(payloadStart).toInt() and 0xFFFF
                    require(audioFormat == 1 || audioFormat == 3) {
                        "Unsupported WAV audio format code: $audioFormat"
                    }
                    channels = (bb.getShort(payloadStart + 2).toInt() and 0xFFFF).coerceIn(1, 2)
                    sampleRate = bb.getInt(payloadStart + 4).coerceIn(8_000, 96_000)
                    bitsPerSample = bb.getShort(payloadStart + 14).toInt() and 0xFFFF
                }
                "data" -> {
                    dataStart = payloadStart
                    dataSize = if (chunkSize == 0 || payloadStart + chunkSize > bytes.size) {
                        (bytes.size - payloadStart).coerceAtLeast(0)
                    } else {
                        chunkSize
                    }
                    break
                }
            }
            val next = payloadStart.toLong() + chunkSize.toLong() + (chunkSize and 1).toLong()
            if (next > bytes.size || next <= offset) break
            offset = next.toInt()
        }

        require(dataStart >= 0) { "RIFF/WAVE payload missing data chunk." }
        val raw = bytes.copyOfRange(dataStart, dataStart + dataSize)
        val pcm16 = if (bitsPerSample == 16) raw else raw
        return DecodedPcmClip(pcm16Le = pcm16, sampleRateHz = sampleRate, channels = channels)
    }
}
