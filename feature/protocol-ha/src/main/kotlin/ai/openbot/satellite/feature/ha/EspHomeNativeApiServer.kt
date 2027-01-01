package ai.openbot.satellite.feature.ha

import ai.openbot.satellite.core.contracts.HaInboundAnnouncement
import ai.openbot.satellite.core.contracts.LiveVoiceStream
import ai.openbot.satellite.feature.ha.esphome.proto.DeviceCapabilitiesResponse
import ai.openbot.satellite.feature.ha.esphome.proto.DeviceInfoResponse
import ai.openbot.satellite.feature.ha.esphome.proto.DisconnectResponse
import ai.openbot.satellite.feature.ha.esphome.proto.EntityCategory
import ai.openbot.satellite.feature.ha.esphome.proto.HelloRequest
import ai.openbot.satellite.feature.ha.esphome.proto.HelloResponse
import ai.openbot.satellite.feature.ha.esphome.proto.ListEntitiesDoneResponse
import ai.openbot.satellite.feature.ha.esphome.proto.ListEntitiesMediaPlayerResponse
import ai.openbot.satellite.feature.ha.esphome.proto.ListEntitiesSensorResponse
import ai.openbot.satellite.feature.ha.esphome.proto.ListEntitiesSwitchResponse
import ai.openbot.satellite.feature.ha.esphome.proto.MediaPlayerCommand
import ai.openbot.satellite.feature.ha.esphome.proto.MediaPlayerCommandRequest
import ai.openbot.satellite.feature.ha.esphome.proto.MediaPlayerFormatPurpose
import ai.openbot.satellite.feature.ha.esphome.proto.MediaPlayerState
import ai.openbot.satellite.feature.ha.esphome.proto.MediaPlayerStateResponse
import ai.openbot.satellite.feature.ha.esphome.proto.MediaPlayerSupportedFormat
import ai.openbot.satellite.feature.ha.esphome.proto.PingResponse
import ai.openbot.satellite.feature.ha.esphome.proto.SensorStateClass
import ai.openbot.satellite.feature.ha.esphome.proto.SensorStateResponse
import ai.openbot.satellite.feature.ha.esphome.proto.SubscribeVoiceAssistantRequest
import ai.openbot.satellite.feature.ha.esphome.proto.SwitchCommandRequest
import ai.openbot.satellite.feature.ha.esphome.proto.SwitchStateResponse
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantAnnounceFinished
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantAnnounceRequest
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantAudio
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantCapabilities
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantConfigurationResponse
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantEvent
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantEventResponse
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantRequest
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantRequestFlag
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantResponse
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantSetConfiguration
import ai.openbot.satellite.feature.ha.esphome.proto.VoiceAssistantWakeWord
import com.google.protobuf.ByteString
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object EspHomeMessageIds {
    const val HELLO_REQUEST = 1
    const val HELLO_RESPONSE = 2
    const val DISCONNECT_REQUEST = 5
    const val DISCONNECT_RESPONSE = 6
    const val PING_REQUEST = 7
    const val PING_RESPONSE = 8
    const val DEVICE_INFO_REQUEST = 9
    const val DEVICE_INFO_RESPONSE = 10
    const val LIST_ENTITIES_REQUEST = 11
    const val LIST_ENTITIES_SENSOR_RESPONSE = 16
    const val LIST_ENTITIES_SWITCH_RESPONSE = 17
    const val LIST_ENTITIES_DONE_RESPONSE = 19
    const val SUBSCRIBE_STATES_REQUEST = 20
    const val SENSOR_STATE_RESPONSE = 25
    const val SWITCH_STATE_RESPONSE = 26
    const val SWITCH_COMMAND_REQUEST = 33
    const val LIST_ENTITIES_MEDIA_PLAYER_RESPONSE = 63
    const val MEDIA_PLAYER_STATE_RESPONSE = 64
    const val MEDIA_PLAYER_COMMAND_REQUEST = 65
    const val SUBSCRIBE_VOICE_ASSISTANT_REQUEST = 89
    const val VOICE_ASSISTANT_REQUEST = 90
    const val VOICE_ASSISTANT_RESPONSE = 91
    const val VOICE_ASSISTANT_EVENT_RESPONSE = 92
    const val VOICE_ASSISTANT_AUDIO = 106
    const val VOICE_ASSISTANT_TIMER_EVENT_RESPONSE = 115
    const val VOICE_ASSISTANT_ANNOUNCE_REQUEST = 119
    const val VOICE_ASSISTANT_ANNOUNCE_FINISHED = 120
    const val VOICE_ASSISTANT_CONFIGURATION_REQUEST = 121
    const val VOICE_ASSISTANT_CONFIGURATION_RESPONSE = 122
    const val VOICE_ASSISTANT_SET_CONFIGURATION = 123
    const val DEVICE_CAPABILITIES_REQUEST = 149
    const val DEVICE_CAPABILITIES_RESPONSE = 150

    // VoiceAssistantFeature bitmask matching Home Assistant / aioesphomeapi.
    const val VA_FEATURE_VOICE_ASSISTANT = 1 shl 0
    const val VA_FEATURE_SPEAKER = 1 shl 1
    const val VA_FEATURE_API_AUDIO = 1 shl 2
    const val VA_FEATURE_TIMERS = 1 shl 3
    const val VA_FEATURE_ANNOUNCE = 1 shl 4
    const val VA_FEATURE_START_CONVERSATION = 1 shl 5
    const val VA_ALL_FEATURES =
        VA_FEATURE_VOICE_ASSISTANT or
            VA_FEATURE_SPEAKER or
            VA_FEATURE_API_AUDIO or
            VA_FEATURE_TIMERS or
            VA_FEATURE_ANNOUNCE or
            VA_FEATURE_START_CONVERSATION

    const val KEY_MIC_MUTE_SWITCH = 1001
    const val KEY_NIGHT_DIM_SWITCH = 1002
    const val KEY_BATTERY_SENSOR = 1003
    const val KEY_MEDIA_PLAYER = 1004
}

data class EspHomeServerDeviceState(
    val micMuted: Boolean = false,
    val nightDim: Boolean = false,
    val batteryPercent: Float = 80f,
    val activeWakeWordId: String = "okay_nabu",
    val mediaState: MediaPlayerState = MediaPlayerState.MEDIA_PLAYER_STATE_IDLE
)

interface EspHomeSatelliteDelegate {
    fun currentDeviceState(): EspHomeServerDeviceState = EspHomeServerDeviceState()
    fun onMicMuteCommand(muted: Boolean) {}
    fun onNightDimCommand(dimmed: Boolean) {}
    fun onActiveWakeWordChanged(wakeWordId: String) {}
    fun onAnnouncementRequested(announcement: HaInboundAnnouncement, onFinished: (Boolean) -> Unit) {
        onFinished(true)
    }
    fun onMediaCommand(command: MediaPlayerCommand?, mediaUrl: String?, isAnnouncement: Boolean) {}
}

/**
 * ESPHome Native API TCP server (`_esphomelib._tcp.local.`, default port `6053`) using
 * MIT `api.proto` (`protobuf-kotlin-lite`) and Noise `NNpsk0` encryption.
 *
 * Strictly inert (zero sockets, zero threads) until [start] is invoked.
 */
class EspHomeNativeApiServer(
    private val delegate: EspHomeSatelliteDelegate = object : EspHomeSatelliteDelegate {},
    private val logger: (String) -> Unit = {}
) {
    private companion object {
        const val MAX_CLIENTS = 4
        const val HANDSHAKE_DEADLINE_MS = 10_000L
    }

    private val running = AtomicBoolean(false)
    private val connectedClients = CopyOnWriteArraySet<ClientSession>()
    private val activeVoiceClientCount = AtomicInteger(0)
    private val clientPool = Executors.newFixedThreadPool(MAX_CLIENTS) { r ->
        Thread(r, "orbit-esphome-client").apply { isDaemon = true }
    }
    private val deadlines = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "orbit-esphome-deadline").apply { isDaemon = true }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var nodeName: String = "reboot-assistant"

    @Volatile
    private var friendlyName: String = "Reboot Assistant"

    @Volatile
    private var roomLabel: String = "ASSISTANT"

    @Volatile
    private var macAddress: String = "02:00:00:00:00:01"

    @Volatile
    private var requireNoiseEncryption: Boolean = true

    @Volatile
    private var noisePsk32: ByteArray? = null

    @Volatile
    var boundPort: Int? = null
        private set

    fun isRunning(): Boolean = running.get() && boundPort != null

    fun hasVoiceSubscriber(): Boolean = activeVoiceClientCount.get() > 0

    @Synchronized
    fun start(
        port: Int,
        nodeName: String,
        friendlyName: String,
        roomLabel: String,
        macAddress: String,
        requireNoiseEncryption: Boolean,
        noisePskBase64: String?
    ) {
        stop()
        val pskBytes = if (!noisePskBase64.isNullOrBlank()) {
            NoiseNNpsk0Handshake.decodeNoisePsk(noisePskBase64)
        } else if (requireNoiseEncryption) {
            throw IllegalStateException("ESPHome Noise PSK is required when encryption is enabled.")
        } else {
            null
        }

        this.nodeName = nodeName.ifBlank { "reboot-assistant" }.take(31)
        this.friendlyName = friendlyName.ifBlank { "Reboot Assistant" }.take(120)
        this.roomLabel = roomLabel.ifBlank { "ASSISTANT" }.take(120)
        this.macAddress = macAddress.ifBlank { "02:00:00:00:00:01" }
        this.requireNoiseEncryption = requireNoiseEncryption
        this.noisePsk32 = pskBytes

        val sock = ServerSocket()
        sock.reuseAddress = true
        sock.bind(InetSocketAddress(port))
        serverSocket = sock
        boundPort = sock.localPort
        running.set(true)

        acceptThread = Thread({ acceptLoop(sock) }, "orbit-esphome-accept").apply {
            isDaemon = true
            start()
        }
        logger("ESPHome Native API listening on TCP ${sock.localPort} (noiseRequired=$requireNoiseEncryption)")
    }

    @Synchronized
    fun stop() {
        running.set(false)
        boundPort = null
        val sock = serverSocket
        serverSocket = null
        runCatching { sock?.close() }
        connectedClients.forEach { it.closeQuietly() }
        connectedClients.clear()
        activeVoiceClientCount.set(0)
        acceptThread?.let { t ->
            if (t !== Thread.currentThread()) {
                runCatching { t.join(500L) }
            }
        }
        acceptThread = null
    }

    fun pushCurrentStates() {
        val state = delegate.currentDeviceState()
        connectedClients.forEach { it.pushDeviceStates(state) }
    }

    /** Starts a live utterance on a subscribed Home Assistant client, or returns null if none is connected. */
    fun openVoiceStream(wakeWordPhrase: String, replyTimeoutMs: Long = 20_000L): LiveVoiceStream? =
        connectedClients.firstOrNull { it.isVoiceSubscribed }?.openVoiceStream(wakeWordPhrase, replyTimeoutMs)

    private fun acceptLoop(sock: ServerSocket) {
        while (running.get() && !sock.isClosed) {
            val client = try {
                sock.accept()
            } catch (_: IOException) {
                break
            }
            if (connectedClients.size >= MAX_CLIENTS) {
                runCatching { client.close() }
                continue
            }
            val session = ClientSession(client)
            connectedClients.add(session)
            clientPool.execute {
                try {
                    session.serve()
                } finally {
                    session.closeQuietly()
                    connectedClients.remove(session)
                }
            }
        }
    }

    private inner class ClientSession(private val socket: Socket) {
        private val input = BufferedInputStream(socket.getInputStream())
        private val output = BufferedOutputStream(socket.getOutputStream())
        private val writeLock = Any()

        @Volatile
        private var useNoise = false

        @Volatile
        private var established = false

        @Volatile
        private var encryptCipher: NoiseCipherState? = null

        @Volatile
        private var decryptCipher: NoiseCipherState? = null

        @Volatile
        var isVoiceSubscribed: Boolean = false
            private set

        @Volatile
        private var statesSubscribed: Boolean = false

        @Volatile
        private var activeTurn: EspHomeVoiceStream? = null

        fun serve() {
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = 120_000
                deadlines.schedule({ if (!established) closeQuietly() }, HANDSHAKE_DEADLINE_MS, TimeUnit.MILLISECONDS)

                // First byte decides Noise (0x01) vs plaintext (0x00).
                val firstByte = input.read()
                if (firstByte < 0) return

                when (firstByte) {
                    EspHomeFrameCodec.PREAMBLE_NOISE -> {
                        if (!performNoiseHandshake()) return
                        useNoise = true
                    }
                    EspHomeFrameCodec.PREAMBLE_PLAINTEXT -> {
                        if (requireNoiseEncryption || !HaNetworkPolicy.isTrustedPath(socket.inetAddress)) {
                            logger("Rejected plaintext ESPHome client.")
                            return
                        }
                        useNoise = false
                        val firstPacket = EspHomeFrameCodec.readPlaintextPacket(input)
                        if (!handlePacket(firstPacket)) return
                    }
                    else -> {
                        logger("Rejected ESPHome client with invalid preamble byte $firstByte.")
                        return
                    }
                }

                established = true
                while (running.get() && !socket.isClosed) {
                    val packet = if (useNoise) {
                        val indicator = input.read()
                        if (indicator < 0) break
                        if (indicator != EspHomeFrameCodec.PREAMBLE_NOISE) break
                        val body = EspHomeFrameCodec.readNoiseFrameBody(input)
                        val dec = decryptCipher ?: break
                        EspHomeFrameCodec.decodeEncryptedPacket(dec, body)
                    } else {
                        val indicator = input.read()
                        if (indicator < 0) break
                        if (indicator != EspHomeFrameCodec.PREAMBLE_PLAINTEXT) break
                        EspHomeFrameCodec.readPlaintextPacket(input)
                    }
                    if (!handlePacket(packet)) break
                }
            } catch (_: EOFException) {
                // Normal client disconnect.
            } catch (err: Exception) {
                if (running.get() && !socket.isClosed) {
                    logger("ESPHome session closed: ${err.javaClass.simpleName}")
                }
            } finally {
                if (isVoiceSubscribed) {
                    isVoiceSubscribed = false
                    activeVoiceClientCount.decrementAndGet()
                }
                activeTurn?.complete("Home Assistant disconnected")
                activeTurn = null
            }
        }

        private fun performNoiseHandshake(): Boolean {
            val psk = noisePsk32 ?: run {
                writeRawNoise(EspHomeFrameCodec.encodeNoiseErrorBody("No encryption key configured"))
                return false
            }

            // Initial byte 0x01 already read; read NOISE_HELLO frame length & body (expected 0 bytes).
            EspHomeFrameCodec.readNoiseFrameBody(input)
            writeRawNoise(EspHomeFrameCodec.encodeNoiseHelloServerBody(nodeName, macAddress))

            // Read client handshake frame (handles pipelined sends cleanly).
            val nextIndicator = input.read()
            if (nextIndicator != EspHomeFrameCodec.PREAMBLE_NOISE) {
                return false
            }
            val hsFrame = EspHomeFrameCodec.readNoiseFrameBody(input)
            if (hsFrame.isEmpty() || hsFrame[0].toInt() != 0x00) {
                writeRawNoise(EspHomeFrameCodec.encodeNoiseErrorBody("Invalid handshake preamble"))
                return false
            }
            val clientHsMsg = hsFrame.copyOfRange(1, hsFrame.size)
            val handshake = NoiseNNpsk0Handshake(role = NoiseNNpsk0Handshake.Role.RESPONDER, psk32 = psk)
            return try {
                handshake.readMessage(clientHsMsg)
                val (serverMsg, pair) = handshake.writeMessage(ByteArray(0))
                val respBody = ByteArray(1 + serverMsg.size)
                respBody[0] = 0x00
                System.arraycopy(serverMsg, 0, respBody, 1, serverMsg.size)
                writeRawNoise(respBody)
                encryptCipher = pair!!.encryptCipher
                decryptCipher = pair.decryptCipher
                true
            } catch (_: SecurityException) {
                writeRawNoise(EspHomeFrameCodec.encodeNoiseErrorBody(EspHomeFrameCodec.HANDSHAKE_MAC_FAILURE_TEXT))
                false
            }
        }

        private fun handlePacket(packet: EspHomePacket): Boolean {
            when (packet.messageType) {
                EspHomeMessageIds.HELLO_REQUEST -> {
                    HelloRequest.parseFrom(packet.payload)
                    sendProto(
                        EspHomeMessageIds.HELLO_RESPONSE,
                        HelloResponse.newBuilder()
                            .setApiVersionMajor(1)
                            .setApiVersionMinor(10)
                            .setServerInfo("Reboot Assistant 0.1.0")
                            .setName(nodeName)
                            .build()
                            .toByteArray()
                    )
                }
                EspHomeMessageIds.PING_REQUEST -> {
                    sendProto(EspHomeMessageIds.PING_RESPONSE, PingResponse.getDefaultInstance().toByteArray())
                }
                EspHomeMessageIds.DISCONNECT_REQUEST -> {
                    sendProto(EspHomeMessageIds.DISCONNECT_RESPONSE, DisconnectResponse.getDefaultInstance().toByteArray())
                    return false
                }
                EspHomeMessageIds.DEVICE_INFO_REQUEST -> {
                    sendProto(
                        EspHomeMessageIds.DEVICE_INFO_RESPONSE,
                        DeviceInfoResponse.newBuilder()
                            .setName(nodeName)
                            .setFriendlyName(friendlyName)
                            .setMacAddress(macAddress)
                            .setEsphomeVersion("2026.1.0")
                            .setModel("Reboot Assistant")
                            .setManufacturer("Reboot Assistant")
                            .setSuggestedArea(roomLabel)
                            .setVoiceAssistantFeatureFlags(EspHomeMessageIds.VA_ALL_FEATURES)
                            .setApiEncryptionSupported(true)
                            .build()
                            .toByteArray()
                    )
                }
                EspHomeMessageIds.DEVICE_CAPABILITIES_REQUEST -> {
                    sendProto(
                        EspHomeMessageIds.DEVICE_CAPABILITIES_RESPONSE,
                        DeviceCapabilitiesResponse.newBuilder()
                            .setVoiceAssistant(
                                VoiceAssistantCapabilities.newBuilder()
                                    .setFeatureFlags(EspHomeMessageIds.VA_ALL_FEATURES)
                                    .build()
                            )
                            .build()
                            .toByteArray()
                    )
                }
                EspHomeMessageIds.LIST_ENTITIES_REQUEST -> sendEntityList()
                EspHomeMessageIds.SUBSCRIBE_STATES_REQUEST -> {
                    statesSubscribed = true
                    pushDeviceStates(delegate.currentDeviceState())
                }
                EspHomeMessageIds.SWITCH_COMMAND_REQUEST -> {
                    val cmd = SwitchCommandRequest.parseFrom(packet.payload)
                    when (cmd.key) {
                        EspHomeMessageIds.KEY_MIC_MUTE_SWITCH -> delegate.onMicMuteCommand(cmd.state)
                        EspHomeMessageIds.KEY_NIGHT_DIM_SWITCH -> delegate.onNightDimCommand(cmd.state)
                    }
                    pushDeviceStates(delegate.currentDeviceState())
                }
                EspHomeMessageIds.MEDIA_PLAYER_COMMAND_REQUEST -> {
                    val cmd = MediaPlayerCommandRequest.parseFrom(packet.payload)
                    if (cmd.key == EspHomeMessageIds.KEY_MEDIA_PLAYER) {
                        delegate.onMediaCommand(
                            command = if (cmd.hasCommand) cmd.command else null,
                            mediaUrl = if (cmd.hasMediaUrl) cmd.mediaUrl else null,
                            isAnnouncement = cmd.hasAnnouncement && cmd.announcement
                        )
                        pushDeviceStates(delegate.currentDeviceState())
                    }
                }
                EspHomeMessageIds.SUBSCRIBE_VOICE_ASSISTANT_REQUEST -> {
                    val req = SubscribeVoiceAssistantRequest.parseFrom(packet.payload)
                    val prev = isVoiceSubscribed
                    isVoiceSubscribed = req.subscribe
                    if (req.subscribe && !prev) {
                        activeVoiceClientCount.incrementAndGet()
                    } else if (!req.subscribe && prev) {
                        activeVoiceClientCount.decrementAndGet()
                    }
                }
                EspHomeMessageIds.VOICE_ASSISTANT_CONFIGURATION_REQUEST -> {
                    val state = delegate.currentDeviceState()
                    sendProto(
                        EspHomeMessageIds.VOICE_ASSISTANT_CONFIGURATION_RESPONSE,
                        VoiceAssistantConfigurationResponse.newBuilder()
                            .addAvailableWakeWords(
                                VoiceAssistantWakeWord.newBuilder()
                                    .setId("okay_nabu")
                                    .setWakeWord("Okay Nabu")
                                    .addTrainedLanguages("en")
                                    .build()
                            )
                            .addAvailableWakeWords(
                                VoiceAssistantWakeWord.newBuilder()
                                    .setId("hey_jarvis")
                                    .setWakeWord("Hey Jarvis")
                                    .addTrainedLanguages("en")
                                    .build()
                            )
                            .addActiveWakeWords(state.activeWakeWordId)
                            .setMaxActiveWakeWords(1)
                            .build()
                            .toByteArray()
                    )
                }
                EspHomeMessageIds.VOICE_ASSISTANT_SET_CONFIGURATION -> {
                    val cfg = VoiceAssistantSetConfiguration.parseFrom(packet.payload)
                    cfg.activeWakeWordsList.firstOrNull()?.let { delegate.onActiveWakeWordChanged(it) }
                }
                EspHomeMessageIds.VOICE_ASSISTANT_ANNOUNCE_REQUEST -> {
                    val req = VoiceAssistantAnnounceRequest.parseFrom(packet.payload)
                    val announcement = HaInboundAnnouncement(
                        text = req.text,
                        mediaUrl = req.mediaId.ifBlank { null },
                        preannounceMediaUrl = req.preannounceMediaId.ifBlank { null },
                        startConversation = req.startConversation,
                        sourceLabel = "HA ESPHome"
                    )
                    delegate.onAnnouncementRequested(announcement) { ok ->
                        runCatching {
                            sendProto(
                                EspHomeMessageIds.VOICE_ASSISTANT_ANNOUNCE_FINISHED,
                                VoiceAssistantAnnounceFinished.newBuilder().setSuccess(ok).build().toByteArray()
                            )
                        }
                    }
                }
                EspHomeMessageIds.VOICE_ASSISTANT_RESPONSE -> {
                    val response = VoiceAssistantResponse.parseFrom(packet.payload)
                    activeTurn?.response?.complete(!response.error)
                }
                EspHomeMessageIds.VOICE_ASSISTANT_EVENT_RESPONSE -> {
                    handleVoiceAssistantEvent(VoiceAssistantEventResponse.parseFrom(packet.payload))
                }
                EspHomeMessageIds.VOICE_ASSISTANT_AUDIO -> {
                    val audio = VoiceAssistantAudio.parseFrom(packet.payload)
                    val turn = activeTurn
                    if (turn != null) {
                        if (!audio.data.isEmpty) turn.appendReplyAudio(audio.data.toByteArray())
                        if (!audio.data2.isEmpty) turn.appendReplyAudio(audio.data2.toByteArray())
                    }
                }
            }
            return true
        }

        private fun handleVoiceAssistantEvent(event: VoiceAssistantEventResponse) {
            val turn = activeTurn ?: return
            val data = event.dataList.associate { it.name to it.value }
            when (event.eventType) {
                VoiceAssistantEvent.VOICE_ASSISTANT_STT_END -> turn.transcript = data["text"]
                VoiceAssistantEvent.VOICE_ASSISTANT_INTENT_END ->
                    turn.continueConversation = data["continue_conversation"] == "1"
                VoiceAssistantEvent.VOICE_ASSISTANT_TTS_START -> turn.replyText = data["text"]
                VoiceAssistantEvent.VOICE_ASSISTANT_TTS_END -> {
                    turn.mediaUrl = data["url"]
                    turn.ttsExpected = true
                }
                VoiceAssistantEvent.VOICE_ASSISTANT_TTS_STREAM_START -> turn.ttsStreaming = true
                VoiceAssistantEvent.VOICE_ASSISTANT_TTS_STREAM_END -> turn.complete()
                VoiceAssistantEvent.VOICE_ASSISTANT_ERROR ->
                    turn.complete(data["message"] ?: data["code"] ?: "Home Assistant pipeline error")
                VoiceAssistantEvent.VOICE_ASSISTANT_RUN_END -> turn.onRunEnd()
                else -> Unit
            }
        }

        fun openVoiceStream(wakeWordPhrase: String, replyTimeoutMs: Long): LiveVoiceStream {
            activeTurn?.cancel()
            val stream = EspHomeVoiceStream(wakeWordPhrase, replyTimeoutMs)
            activeTurn = stream
            stream.startSending()
            return stream
        }

        inner class EspHomeVoiceStream(
            private val wakeWordPhrase: String,
            replyTimeoutMs: Long
        ) : QueuedLiveVoiceStream(replyTimeoutMs) {
            val response = CompletableFuture<Boolean>()

            @Volatile var ttsExpected = false
            @Volatile var ttsStreaming = false

            override fun begin(): Boolean {
                sendProto(
                    EspHomeMessageIds.VOICE_ASSISTANT_REQUEST,
                    VoiceAssistantRequest.newBuilder()
                        .setStart(true)
                        .setFlags(VoiceAssistantRequestFlag.VOICE_ASSISTANT_REQUEST_USE_VAD_VALUE)
                        .setWakeWordPhrase(wakeWordPhrase)
                        .build()
                        .toByteArray()
                )
                val ok = runCatching { response.get(3, TimeUnit.SECONDS) }.getOrDefault(false)
                accepted = ok
                return ok
            }

            override fun sendAudio(pcm: ByteArray) {
                var offset = 0
                while (offset < pcm.size) {
                    val end = minOf(pcm.size, offset + 1024)
                    sendProto(
                        EspHomeMessageIds.VOICE_ASSISTANT_AUDIO,
                        VoiceAssistantAudio.newBuilder()
                            .setData(ByteString.copyFrom(pcm, offset, end - offset))
                            .build()
                            .toByteArray()
                    )
                    offset = end
                }
            }

            override fun sendEnd() {
                sendProto(
                    EspHomeMessageIds.VOICE_ASSISTANT_AUDIO,
                    VoiceAssistantAudio.newBuilder().setEnd(true).build().toByteArray()
                )
            }

            override fun sendAbort() {
                sendProto(
                    EspHomeMessageIds.VOICE_ASSISTANT_REQUEST,
                    VoiceAssistantRequest.newBuilder().setStart(false).build().toByteArray()
                )
            }

            /** HA may end the run before it starts streaming the reply audio, so allow a short grace. */
            fun onRunEnd() {
                if (!ttsExpected) {
                    complete()
                } else {
                    thread(isDaemon = true) {
                        Thread.sleep(2_000L)
                        if (!ttsStreaming) complete()
                    }
                }
            }

            override fun playbackFinished() {
                // The caller may be the main thread, where socket writes are not allowed.
                thread(isDaemon = true) {
                    runCatching {
                        sendProto(
                            EspHomeMessageIds.VOICE_ASSISTANT_ANNOUNCE_FINISHED,
                            VoiceAssistantAnnounceFinished.newBuilder().setSuccess(true).build().toByteArray()
                        )
                    }
                }
            }
        }

        private fun sendEntityList() {
            sendProto(
                EspHomeMessageIds.LIST_ENTITIES_SWITCH_RESPONSE,
                ListEntitiesSwitchResponse.newBuilder()
                    .setObjectId("mic_mute")
                    .setKey(EspHomeMessageIds.KEY_MIC_MUTE_SWITCH)
                    .setName("Mic Mute")
                    .setIcon("mdi:microphone-off")
                    .setEntityCategory(EntityCategory.ENTITY_CATEGORY_CONFIG)
                    .build()
                    .toByteArray()
            )
            sendProto(
                EspHomeMessageIds.LIST_ENTITIES_SWITCH_RESPONSE,
                ListEntitiesSwitchResponse.newBuilder()
                    .setObjectId("night_dim")
                    .setKey(EspHomeMessageIds.KEY_NIGHT_DIM_SWITCH)
                    .setName("Night Dim")
                    .setIcon("mdi:brightness-4")
                    .setEntityCategory(EntityCategory.ENTITY_CATEGORY_CONFIG)
                    .build()
                    .toByteArray()
            )
            sendProto(
                EspHomeMessageIds.LIST_ENTITIES_SENSOR_RESPONSE,
                ListEntitiesSensorResponse.newBuilder()
                    .setObjectId("battery_level")
                    .setKey(EspHomeMessageIds.KEY_BATTERY_SENSOR)
                    .setName("Battery Level")
                    .setIcon("mdi:battery")
                    .setUnitOfMeasurement("%")
                    .setAccuracyDecimals(0)
                    .setDeviceClass("battery")
                    .setStateClass(SensorStateClass.STATE_CLASS_MEASUREMENT)
                    .setEntityCategory(EntityCategory.ENTITY_CATEGORY_DIAGNOSTIC)
                    .build()
                    .toByteArray()
            )
            sendProto(
                EspHomeMessageIds.LIST_ENTITIES_MEDIA_PLAYER_RESPONSE,
                ListEntitiesMediaPlayerResponse.newBuilder()
                    .setObjectId("media_player")
                    .setKey(EspHomeMessageIds.KEY_MEDIA_PLAYER)
                    .setName("Satellite Media Player")
                    .setSupportsPause(false)
                    .addSupportedFormats(
                        MediaPlayerSupportedFormat.newBuilder()
                            .setFormat("wav")
                            .setSampleRate(16_000)
                            .setNumChannels(1)
                            .setSampleBytes(2)
                            .setPurpose(MediaPlayerFormatPurpose.MEDIA_PLAYER_FORMAT_PURPOSE_ANNOUNCEMENT)
                            .build()
                    )
                    .build()
                    .toByteArray()
            )
            sendProto(
                EspHomeMessageIds.LIST_ENTITIES_DONE_RESPONSE,
                ListEntitiesDoneResponse.getDefaultInstance().toByteArray()
            )
        }

        fun pushDeviceStates(state: EspHomeServerDeviceState) {
            if (!statesSubscribed) return
            runCatching {
                sendProto(
                    EspHomeMessageIds.SWITCH_STATE_RESPONSE,
                    SwitchStateResponse.newBuilder()
                        .setKey(EspHomeMessageIds.KEY_MIC_MUTE_SWITCH)
                        .setState(state.micMuted)
                        .build()
                        .toByteArray()
                )
                sendProto(
                    EspHomeMessageIds.SWITCH_STATE_RESPONSE,
                    SwitchStateResponse.newBuilder()
                        .setKey(EspHomeMessageIds.KEY_NIGHT_DIM_SWITCH)
                        .setState(state.nightDim)
                        .build()
                        .toByteArray()
                )
                sendProto(
                    EspHomeMessageIds.SENSOR_STATE_RESPONSE,
                    SensorStateResponse.newBuilder()
                        .setKey(EspHomeMessageIds.KEY_BATTERY_SENSOR)
                        .setState(state.batteryPercent)
                        .build()
                        .toByteArray()
                )
                sendProto(
                    EspHomeMessageIds.MEDIA_PLAYER_STATE_RESPONSE,
                    MediaPlayerStateResponse.newBuilder()
                        .setKey(EspHomeMessageIds.KEY_MEDIA_PLAYER)
                        .setState(state.mediaState)
                        .setVolume(1.0f)
                        .setMuted(false)
                        .build()
                        .toByteArray()
                )
            }
        }

        private fun writeRawNoise(body: ByteArray) {
            synchronized(writeLock) {
                output.write(EspHomeFrameCodec.encodeNoiseFrame(body))
                output.flush()
            }
        }

        private fun sendProto(messageType: Int, protoBytes: ByteArray) {
            synchronized(writeLock) {
                val frame = if (useNoise) {
                    val enc = encryptCipher ?: throw IOException("Missing Noise encrypt cipher.")
                    EspHomeFrameCodec.encodeEncryptedPacket(enc, messageType, protoBytes)
                } else {
                    EspHomeFrameCodec.encodePlaintextPacket(messageType, protoBytes)
                }
                output.write(frame)
                output.flush()
            }
        }

        fun closeQuietly() {
            runCatching { socket.close() }
        }
    }
}
