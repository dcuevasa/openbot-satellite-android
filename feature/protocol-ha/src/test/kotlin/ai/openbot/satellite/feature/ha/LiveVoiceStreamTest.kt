package ai.openbot.satellite.feature.ha

import ai.openbot.satellite.core.contracts.LiveVoiceStream
import ai.openbot.satellite.feature.ha.esphome.proto.SubscribeVoiceAssistantRequest
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantAudio
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantEvent
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantEventData
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantEventResponse
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantRequest
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantResponse
import com.google.protobuf.ByteString
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.Socket

private val SAMPLES = shortArrayOf(1, -2, 300)
private val SAMPLE_BYTES = byteArrayOf(1, 0, -2, -1, 44, 1)

private fun <T> eventually(block: () -> T?): T {
    val deadline = System.currentTimeMillis() + 5_000
    while (System.currentTimeMillis() < deadline) {
        block()?.let { return it }
        Thread.sleep(10)
    }
    error("timed out")
}

class EspHomeLiveStreamTest {
    private class Client(port: Int) : AutoCloseable {
        private val socket = Socket("127.0.0.1", port).apply { soTimeout = 5_000 }
        private val input = BufferedInputStream(socket.getInputStream())

        fun send(type: Int, bytes: ByteArray) {
            socket.getOutputStream().write(EspHomeFrameCodec.encodePlaintextPacket(type, bytes))
        }

        fun receive(): EspHomePacket {
            assertEquals(EspHomeFrameCodec.PREAMBLE_PLAINTEXT, input.read())
            return EspHomeFrameCodec.readPlaintextPacket(input)
        }

        fun event(type: VoiceAssistantEvent, vararg data: Pair<String, String>) {
            val builder = VoiceAssistantEventResponse.newBuilder().setEventType(type)
            data.forEach { (k, v) -> builder.addData(VoiceAssistantEventData.newBuilder().setName(k).setValue(v)) }
            send(EspHomeMessageIds.VOICE_ASSISTANT_EVENT_RESPONSE, builder.build().toByteArray())
        }

        override fun close() = socket.close()
    }

    private fun withSubscriber(block: (EspHomeNativeApiServer, Client) -> Unit) {
        val server = EspHomeNativeApiServer()
        server.start(0, "orbit-test", "Orbit", "Lab", "02:00:00:00:00:02", false, null)
        try {
            Client(server.boundPort!!).use { client ->
                client.send(
                    EspHomeMessageIds.SUBSCRIBE_VOICE_ASSISTANT_REQUEST,
                    SubscribeVoiceAssistantRequest.newBuilder().setSubscribe(true).build().toByteArray()
                )
                eventually { if (server.hasVoiceSubscriber()) true else null }
                block(server, client)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun streamsAudioOnlyAfterAcceptanceAndCollectsReply() = withSubscriber { server, client ->
        val stream: LiveVoiceStream = server.openVoiceStream("Okay Nabu")!!
        stream.write(SAMPLES, SAMPLES.size)
        val request = VoiceAssistantRequest.parseFrom(client.receive().payload)
        assertTrue(request.start)
        assertEquals(1, request.flags)
        client.send(
            EspHomeMessageIds.VOICE_ASSISTANT_RESPONSE,
            VoiceAssistantResponse.getDefaultInstance().toByteArray()
        )
        // Audio arrives while the utterance is still open.
        assertArrayEquals(SAMPLE_BYTES, VoiceAssistantAudio.parseFrom(client.receive().payload).data.toByteArray())
        stream.end()
        assertTrue(VoiceAssistantAudio.parseFrom(client.receive().payload).end)

        client.event(VoiceAssistantEvent.VOICE_ASSISTANT_STT_END, "text" to "turn on the lamp")
        client.event(VoiceAssistantEvent.VOICE_ASSISTANT_TTS_START, "text" to "Done")
        client.event(VoiceAssistantEvent.VOICE_ASSISTANT_TTS_END, "url" to "http://ha/reply.wav")
        client.event(VoiceAssistantEvent.VOICE_ASSISTANT_RUN_END)
        client.event(VoiceAssistantEvent.VOICE_ASSISTANT_TTS_STREAM_START)
        client.send(
            EspHomeMessageIds.VOICE_ASSISTANT_AUDIO,
            VoiceAssistantAudio.newBuilder().setData(ByteString.copyFrom(byteArrayOf(9, 8))).build().toByteArray()
        )
        client.event(VoiceAssistantEvent.VOICE_ASSISTANT_TTS_STREAM_END)

        val result = runBlocking { stream.awaitResult() }
        assertTrue(result.accepted)
        assertNull(result.error)
        assertEquals("turn on the lamp", result.transcript)
        assertEquals("Done", result.replyText)
        assertArrayEquals(byteArrayOf(9, 8), result.replyPcm16Le)
        stream.playbackFinished()
        assertEquals(EspHomeMessageIds.VOICE_ASSISTANT_ANNOUNCE_FINISHED, client.receive().messageType)
    }

    @Test
    fun refusedRequestIsReportedAsNotAccepted() = withSubscriber { server, client ->
        val stream = server.openVoiceStream("Okay Nabu")!!
        client.receive()
        client.send(
            EspHomeMessageIds.VOICE_ASSISTANT_RESPONSE,
            VoiceAssistantResponse.newBuilder().setError(true).build().toByteArray()
        )
        stream.end()
        val result = runBlocking { stream.awaitResult() }
        assertFalse(result.accepted)
        assertNotNull(result.error)
    }

    @Test
    fun noSubscriberMeansNoStream() {
        val server = EspHomeNativeApiServer()
        server.start(0, "n", "f", "r", "02:00:00:00:00:02", false, null)
        try {
            assertNull(server.openVoiceStream("Okay Nabu"))
        } finally {
            server.stop()
        }
    }
}

class WyomingLiveStreamTest {
    @Test
    fun runsPipelineAndKeepsReplyTextOutOfAnnouncements() {
        var announcements = 0
        var active = false
        val server = WyomingSatelliteServer(
            delegate = object : WyomingSatelliteDelegate {
                override fun onSatelliteRunStateChanged(running: Boolean) {
                    active = running
                }

                override fun onAnnouncementRequested(
                    announcement: ai.openbot.satellite.core.contracts.HaInboundAnnouncement,
                    onFinished: () -> Unit
                ) {
                    announcements++
                }
            }
        )
        server.start(0, setOf(InetAddress.getByName("127.0.0.1")))
        try {
            assertNull(server.openVoiceStream("okay_nabu"))
            Socket("127.0.0.1", server.boundPort!!).use { socket ->
                socket.soTimeout = 5_000
                val input = BufferedInputStream(socket.getInputStream())
                val output = socket.getOutputStream()
                fun send(event: WyomingEvent) = WyomingEventCodec.writeEvent(output, event)
                fun next() = WyomingEventCodec.readEvent(input)!!

                send(WyomingEvent("run-satellite"))
                assertEquals("satellite-connected", next().type)
                eventually { if (active) true else null }

                val stream = server.openVoiceStream("okay_nabu")!!
                stream.write(SAMPLES, SAMPLES.size)
                assertEquals("detection", next().type)
                val run = next()
                assertEquals("run-pipeline", run.type)
                assertEquals("asr", run.data["start_stage"]!!.jsonPrimitive.content)
                assertEquals("streaming-started", next().type)
                assertEquals("audio-start", next().type)
                assertArrayEquals(SAMPLE_BYTES, next().payload)
                stream.end()
                assertEquals("audio-stop", next().type)
                assertEquals("streaming-stopped", next().type)

                send(WyomingEvent("transcript", buildJsonObject { put("text", "lamp on") }))
                send(WyomingEvent("synthesize", buildJsonObject { put("text", "Done") }))
                send(WyomingEvent("audio-start", buildJsonObject { put("rate", 22_050) }))
                send(WyomingEvent("audio-chunk", payload = byteArrayOf(5, 6)))
                send(WyomingEvent("audio-stop"))

                val result = runBlocking { stream.awaitResult() }
                assertTrue(result.accepted)
                assertEquals("lamp on", result.transcript)
                assertEquals("Done", result.replyText)
                assertEquals(22_050, result.replySampleRateHz)
                assertArrayEquals(byteArrayOf(5, 6), result.replyPcm16Le)
                assertEquals(0, announcements)
            }
        } finally {
            server.stop()
        }
    }
}
