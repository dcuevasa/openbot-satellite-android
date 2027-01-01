package ai.openbot.satellite.feature.ha

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class WyomingOutboundLimitsTest {
    /** A one-connection endpoint that waits for the request, then runs [reply]. */
    private fun <T> withEndpoint(
        requestEnd: String,
        reply: (OutputStream) -> Unit,
        block: (WyomingHostPort) -> T
    ): T {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        val input = BufferedInputStream(socket.getInputStream())
                        while (WyomingEventCodec.readEvent(input)?.type.let { it != null && it != requestEnd }) Unit
                        reply(socket.getOutputStream())
                        // Keep the connection open until the client gives up.
                        while (input.read() >= 0) Unit
                    }
                }
            }
            return block(WyomingHostPort("127.0.0.1", server.localPort))
        }
    }

    private fun OutputStream.send(event: WyomingEvent) = WyomingEventCodec.writeEvent(this, event)

    private fun audioStart(rate: Int) =
        WyomingEvent("audio-start", buildJsonObject { put("rate", rate); put("channels", 1); put("width", 2) })

    private fun failsWithin(millis: Long, block: () -> Unit): String {
        val started = System.currentTimeMillis()
        val error = assertThrows(IOException::class.java) { block() }
        assertTrue("took too long", System.currentTimeMillis() - started < millis)
        return error.message.orEmpty()
    }

    private fun tts(endpoint: WyomingHostPort, deadlineMs: Long = 10_000L) = runBlocking {
        WyomingTtsClient({ endpoint }, deadlineMs).synthesizePcm("hello", null)
    }

    private fun stt(endpoint: WyomingHostPort, deadlineMs: Long = 10_000L) = runBlocking {
        WyomingSttClient({ endpoint }, deadlineMs).transcribe(ByteArray(3200), null)
    }

    @Test
    fun ttsReturnsBoundedAudio() = withEndpoint("synthesize", {
        it.send(audioStart(16_000))
        it.send(WyomingEvent("audio-chunk", payload = ByteArray(320)))
        it.send(WyomingEvent("audio-stop"))
    }) { assertEquals(364, tts(it).size) }

    @Test
    fun ttsRejectsBadFormat() = withEndpoint("synthesize", { it.send(audioStart(1_000_000)) }) { endpoint ->
        assertTrue(failsWithin(5_000) { tts(endpoint) }.contains("format"))
    }

    @Test
    fun ttsRequiresOneAudioStartBeforeAudio() {
        withEndpoint("synthesize", { it.send(WyomingEvent("audio-chunk", payload = ByteArray(2))) }) { endpoint ->
            assertTrue(failsWithin(5_000) { tts(endpoint) }.contains("before audio-start"))
        }
        withEndpoint("synthesize", {
            it.send(audioStart(16_000))
            it.send(audioStart(16_000))
        }) { endpoint ->
            assertTrue(failsWithin(5_000) { tts(endpoint) }.contains("second audio-start"))
        }
    }

    @Test
    fun deadlineCoversNameResolution() {
        val message = failsWithin(3_000) {
            WyomingOutbound.use(
                WyomingHostPort("slow.invalid", 10_300),
                deadlineMs = 300,
                resolve = { Thread.sleep(10_000); InetAddress.getByName("127.0.0.1") }
            ) { _, _ -> }
        }
        assertTrue(message, message.contains("deadline"))
    }

    @Test
    fun ttsAbortsAtTheCumulativeCap() = withEndpoint("synthesize", { out ->
        out.send(audioStart(48_000))
        val chunk = WyomingEvent("audio-chunk", payload = ByteArray(1024 * 1024))
        while (true) out.send(chunk)
    }) { endpoint ->
        assertTrue(failsWithin(8_000) { tts(endpoint) }.contains("limit"))
    }

    @Test
    fun ttsDripFeedHitsTheAbsoluteDeadline() = withEndpoint("synthesize", { out ->
        out.send(audioStart(16_000))
        while (true) {
            out.send(WyomingEvent("audio-chunk", payload = ByteArray(2)))
            Thread.sleep(50)
        }
    }) { endpoint ->
        assertTrue(failsWithin(5_000) { tts(endpoint, deadlineMs = 500) }.contains("deadline"))
    }

    @Test
    fun sttDripFeedHitsTheAbsoluteDeadline() = withEndpoint("audio-stop", { out ->
        while (true) {
            out.send(WyomingEvent("transcript-chunk"))
            Thread.sleep(50)
        }
    }) { endpoint ->
        assertTrue(failsWithin(5_000) { stt(endpoint, deadlineMs = 500) }.contains("deadline"))
    }

    @Test
    fun sttStopsAfterTooManyEvents() = withEndpoint("audio-stop", { out ->
        repeat(1_100) { out.send(WyomingEvent("transcript-chunk")) }
    }) { endpoint ->
        assertTrue(failsWithin(5_000) { stt(endpoint) }.contains("too many"))
    }

    @Test
    fun proberCannotBeHeldOpenByADrippedHeader() = withEndpoint("describe", { out ->
        while (true) {
            out.write('{'.code)
            out.flush()
            Thread.sleep(50)
        }
    }) { endpoint ->
        val (ok, _) = runBlocking { WyomingEndpointProber.probe(endpoint, timeoutMs = 500) }
        assertFalse(ok)
    }
}
