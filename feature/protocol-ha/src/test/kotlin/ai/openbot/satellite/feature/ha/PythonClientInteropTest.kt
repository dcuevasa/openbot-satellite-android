package ai.openbot.satellite.feature.ha

import ai.openbot.satellite.core.contracts.HaInboundAnnouncement
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Drives the Kotlin servers with the real `aioesphomeapi` and `wyoming` Python clients, which
 * play Home Assistant. Skipped unless `ORBIT_INTEROP_PYTHON` points to an interpreter that
 * has both packages:
 *
 * `ORBIT_INTEROP_PYTHON=/path/to/python ./gradlew :feature:protocol-ha:testDebugUnitTest`
 */
class PythonClientInteropTest {
    private val python = System.getenv("ORBIT_INTEROP_PYTHON")

    private val utterance = ShortArray(4_000) { (it % 251).toShort() }

    private fun client(vararg args: String): Process {
        val script = File(javaClass.classLoader!!.getResource("interop_client.py")!!.toURI())
        return ProcessBuilder(listOf(python!!, script.absolutePath) + args)
            .redirectErrorStream(true)
            .start()
    }

    private fun Process.assertPassed() {
        assertTrue("client did not finish", waitFor(30, TimeUnit.SECONDS))
        val log = inputStream.bufferedReader().readText()
        println(log)
        assertEquals(log, 0, exitValue())
    }

    private fun <T> eventually(block: () -> T?): T {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            block()?.let { return it }
            Thread.sleep(50)
        }
        error("timed out waiting for the Python client")
    }

    @Test
    fun aioesphomeapiNoiseHandshakeEntitiesAnnounceAndVoiceTurn() {
        assumeTrue(python != null)
        val psk = NoiseNNpsk0Handshake.generateNoisePskBase64()
        var announced: String? = null
        var micMuted: Boolean? = null
        val server = EspHomeNativeApiServer(
            delegate = object : EspHomeSatelliteDelegate {
                override fun onMicMuteCommand(muted: Boolean) {
                    micMuted = muted
                }

                override fun onAnnouncementRequested(
                    announcement: HaInboundAnnouncement,
                    onFinished: (Boolean) -> Unit
                ) {
                    announced = announcement.text
                    onFinished(true)
                }
            }
        )
        server.start(0, "orbit-interop", "Orbit Interop", "Lab", "02:00:00:00:00:02", true, psk)
        try {
            val process = client("esphome", server.boundPort!!.toString(), psk)
            eventually { if (server.hasVoiceSubscriber() && announced != null) true else null }
            val stream = server.openVoiceStream("Okay Nabu")!!
            stream.write(utterance, utterance.size)
            stream.end()
            val result = runBlocking { stream.awaitResult() }
            assertTrue(result.error ?: "not accepted", result.accepted && result.error == null)
            assertEquals("turn on the lamp", result.transcript)
            assertEquals("Done", result.replyText)
            assertArrayEquals(ByteArray(640) { 7 }, result.replyPcm16Le)
            stream.playbackFinished()
            process.assertPassed()
            assertEquals("Dinner is ready", announced)
            assertEquals(true, micMuted)
        } finally {
            server.stop()
        }
    }

    @Test
    fun wyomingClientDescribeAndAudioRoundTrip() {
        assumeTrue(python != null)
        val server = WyomingSatelliteServer()
        server.start(0, setOf(InetAddress.getByName("127.0.0.1")))
        try {
            val process = client("wyoming", server.boundPort!!.toString())
            // The client reports run-satellite before it starts reading pipeline events.
            val stream = eventually { server.openVoiceStream("okay_nabu") }
            stream.write(utterance, utterance.size)
            stream.end()
            val result = runBlocking { stream.awaitResult() }
            assertTrue(result.error ?: "not accepted", result.accepted && result.error == null)
            assertEquals("turn on the lamp", result.transcript)
            assertEquals("Done", result.replyText)
            assertArrayEquals(ByteArray(640) { 7 }, result.replyPcm16Le)
            stream.playbackFinished()
            process.assertPassed()
        } finally {
            server.stop()
        }
    }
}
