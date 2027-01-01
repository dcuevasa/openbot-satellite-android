package ai.openbot.satellite.feature.ha

import ai.openbot.satellite.core.contracts.BackendProtocol
import ai.openbot.satellite.core.contracts.HaInboundAnnouncement
import ai.openbot.satellite.core.contracts.LiveVoiceStream
import ai.openbot.satellite.core.contracts.SttProvider
import ai.openbot.satellite.core.contracts.TtsProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

data class WyomingEvent(
    val type: String,
    val data: JsonObject = JsonObject(emptyMap()),
    val payload: ByteArray? = null,
    val version: String? = "1.7.0"
)

data class WyomingHostPort(val host: String, val port: Int) {
    companion object {
        fun parse(raw: String, defaultPort: Int): WyomingHostPort? {
            val cleaned = raw.trim()
                .removePrefix("tcp://")
                .removePrefix("wyoming://")
                .trimEnd('/')
            if (cleaned.isEmpty()) return null
            val colonIdx = cleaned.lastIndexOf(':')
            return if (colonIdx > 0 && !cleaned.endsWith("]")) {
                val host = cleaned.substring(0, colonIdx).trim('[', ']', ' ')
                val port = cleaned.substring(colonIdx + 1).toIntOrNull() ?: return null
                if (host.isEmpty() || port !in 1..65535) null else WyomingHostPort(host, port)
            } else {
                val host = cleaned.trim('[', ']', ' ')
                if (host.isEmpty()) null else WyomingHostPort(host, defaultPort)
            }
        }
    }
}

data class WyomingAudioClip(
    val pcm16Le: ByteArray,
    val sampleRateHz: Int,
    val channels: Int
)

/**
 * Pure-Kotlin local WAV helper so `:feature:protocol-ha` stays independent of `:feature:protocol-openbot`.
 */
object WyomingWavHelper {
    fun encodePcm16MonoWav(pcm16Le: ByteArray, sampleRateHz: Int = 16_000, channels: Int = 1): ByteArray {
        val dataSize = pcm16Le.size
        val byteRate = sampleRateHz * channels * 2
        val blockAlign = channels * 2
        val out = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray(Charsets.US_ASCII))
        out.putInt(36 + dataSize)
        out.put("WAVE".toByteArray(Charsets.US_ASCII))
        out.put("fmt ".toByteArray(Charsets.US_ASCII))
        out.putInt(16)
        out.putShort(1) // PCM
        out.putShort(channels.toShort())
        out.putInt(sampleRateHz)
        out.putInt(byteRate)
        out.putShort(blockAlign.toShort())
        out.putShort(16)
        out.put("data".toByteArray(Charsets.US_ASCII))
        out.putInt(dataSize)
        out.put(pcm16Le)
        return out.array()
    }

    fun decodeWavOrPcm(bytes: ByteArray, defaultSampleRateHz: Int = 16_000): WyomingAudioClip {
        if (bytes.size >= 44 &&
            String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE"
        ) {
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var offset = 12
            var sampleRate = defaultSampleRateHz
            var channels = 1
            while (offset + 8 <= bytes.size) {
                val id = String(bytes, offset, 4, Charsets.US_ASCII)
                val size = bb.getInt(offset + 4)
                if (size < 0) break
                val start = offset + 8
                when (id) {
                    "fmt " -> if (size >= 16 && start + 16 <= bytes.size) {
                        channels = (bb.getShort(start + 2).toInt() and 0xFFFF).coerceAtLeast(1)
                        sampleRate = bb.getInt(start + 4).coerceAtLeast(8_000)
                    }
                    "data" -> {
                        val safeLen = minOf(size, bytes.size - start)
                        return WyomingAudioClip(bytes.copyOfRange(start, start + safeLen), sampleRate, channels)
                    }
                }
                offset = start + size + (size and 1)
            }
        }
        return WyomingAudioClip(bytes, defaultSampleRateHz, 1)
    }
}

/**
 * OHF-Voice Wyoming wire codec (MIT specification):
 * `<json-header>\n[<data_length bytes UTF-8 JSON>][<payload_length bytes raw binary>]`
 *
 * Strictly reads byte-by-byte from a binary [InputStream] so buffered character readers
 * can never over-read past `\n` into raw PCM payloads.
 */
object WyomingEventCodec {
    private val json = Json { ignoreUnknownKeys = true }
    private const val MAX_HEADER_BYTES = 16_384
    private const val MAX_DATA_BYTES = 256 * 1024
    private const val MAX_PAYLOAD_BYTES = 1024 * 1024

    fun encode(event: WyomingEvent): ByteArray {
        val dataBytes = if (event.data.isNotEmpty()) {
            event.data.toString().toByteArray(Charsets.UTF_8)
        } else {
            null
        }
        val payloadBytes = event.payload?.takeIf { it.isNotEmpty() }

        val header = buildJsonObject {
            put("type", event.type)
            if (!event.version.isNullOrBlank()) {
                put("version", event.version)
            }
            if (dataBytes != null) {
                put("data_length", dataBytes.size)
            }
            if (payloadBytes != null) {
                put("payload_length", payloadBytes.size)
            }
        }
        val headerLine = (header.toString() + "\n").toByteArray(Charsets.UTF_8)
        val total = headerLine.size + (dataBytes?.size ?: 0) + (payloadBytes?.size ?: 0)
        val out = ByteArrayOutputStream(total)
        out.write(headerLine)
        if (dataBytes != null) out.write(dataBytes)
        if (payloadBytes != null) out.write(payloadBytes)
        return out.toByteArray()
    }

    fun writeEvent(output: OutputStream, event: WyomingEvent) {
        output.write(encode(event))
        output.flush()
    }

    fun readEvent(input: InputStream): WyomingEvent? {
        val headerLine = readLineBytes(input) ?: return null
        if (headerLine.isEmpty()) return null
        val headerJson = json.parseToJsonElement(String(headerLine, Charsets.UTF_8)).jsonObject
        val type = headerJson["type"]?.jsonPrimitive?.content ?: throw IOException("Wyoming header missing type.")
        val version = headerJson["version"]?.jsonPrimitive?.content

        val mergedData = LinkedHashMap<String, JsonElement>()
        val inlineData = headerJson["data"]
        if (inlineData is JsonObject) {
            mergedData.putAll(inlineData)
        }

        val dataLen = headerJson["data_length"]?.jsonPrimitive?.intOrNull ?: 0
        if (dataLen < 0 || dataLen > MAX_DATA_BYTES) {
            throw IOException("Invalid Wyoming data_length=$dataLen")
        }
        if (dataLen > 0) {
            val dataBytes = readExact(input, dataLen)
            val parsedData = json.parseToJsonElement(String(dataBytes, Charsets.UTF_8)).jsonObject
            mergedData.putAll(parsedData)
        }

        val payloadLen = headerJson["payload_length"]?.jsonPrimitive?.intOrNull ?: 0
        if (payloadLen < 0 || payloadLen > MAX_PAYLOAD_BYTES) {
            throw IOException("Invalid Wyoming payload_length=$payloadLen")
        }
        val payload = if (payloadLen > 0) readExact(input, payloadLen) else null
        return WyomingEvent(
            type = type,
            data = JsonObject(mergedData),
            payload = payload,
            version = version
        )
    }

    private fun readLineBytes(input: InputStream): ByteArray? {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (buf.size() == 0) null else throw EOFException("Truncated Wyoming header line.")
            }
            if (b == '\n'.code) {
                return buf.toByteArray()
            }
            if (b != '\r'.code) {
                buf.write(b)
            }
            if (buf.size() > MAX_HEADER_BYTES) {
                throw IOException("Wyoming header line exceeded limit.")
            }
        }
    }

    private fun readExact(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(buf, offset, length - offset)
            if (n < 0) throw EOFException("Truncated Wyoming frame after $offset/$length bytes.")
            offset += n
        }
        return buf
    }
}

interface WyomingSatelliteDelegate {
    fun areaName(): String = "ASSISTANT"
    fun activeWakeWord(): String = "okay_nabu"
    fun onSatelliteRunStateChanged(running: Boolean) {}
    fun onTranscriptReceived(text: String) {}
    fun onAnnouncementRequested(announcement: HaInboundAnnouncement, onFinished: () -> Unit) {
        onFinished()
    }
    fun onTtsPcmReceived(clip: WyomingAudioClip, onFinished: () -> Unit) {
        onFinished()
    }
}

/**
 * Optional Wyoming satellite TCP server (`_wyoming._tcp.local.`, default port `10700`).
 * Strictly inert (zero sockets, zero threads) until [start] is invoked.
 */
class WyomingSatelliteServer(
    private val delegate: WyomingSatelliteDelegate = object : WyomingSatelliteDelegate {},
    private val logger: (String) -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private val sessions = CopyOnWriteArraySet<SatelliteSession>()
    private val pool = Executors.newFixedThreadPool(MAX_SESSIONS) { r ->
        Thread(r, "orbit-wyoming-client").apply { isDaemon = true }
    }
    private val deadlines = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "orbit-wyoming-deadline").apply { isDaemon = true }
    }
    private val slots = Semaphore(MAX_SESSIONS)

    @Volatile
    private var pinnedSession: SatelliteSession? = null

    @Volatile
    private var authToken: String? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var friendlyName: String = "Reboot Assistant"

    @Volatile
    var boundPort: Int? = null
        private set

    fun isRunning(): Boolean = running.get() && boundPort != null

    @Volatile
    private var allowedClients: Set<InetAddress> = emptySet()

    /**
     * Wyoming has no authentication and is unencrypted, so the server binds to loopback or a
     * VPN address, accepts only listed peers and pins the first one that runs the satellite.
     * With [authToken], a peer must first send `auth` with that token; stock Home Assistant
     * cannot, so it is for clients or proxies that can.
     */
    @Synchronized
    fun start(
        port: Int,
        allowedClients: Set<InetAddress>,
        friendlyName: String = "Reboot Assistant",
        bindAddress: InetAddress = InetAddress.getByName("127.0.0.1"),
        authToken: String? = null
    ) {
        stop()
        require(bindAddress.isLoopbackAddress || HaNetworkPolicy.isTailscaleRange(bindAddress)) {
            "Wyoming binds only to loopback or VPN addresses."
        }
        this.authToken = authToken?.takeIf { it.isNotBlank() }
        require(allowedClients.isNotEmpty()) { "Wyoming needs at least one allowed client address." }
        this.allowedClients = allowedClients
        this.friendlyName = friendlyName.ifBlank { "Reboot Assistant" }
        val sock = ServerSocket()
        sock.reuseAddress = true
        sock.bind(InetSocketAddress(bindAddress, port), MAX_SESSIONS)
        serverSocket = sock
        boundPort = sock.localPort
        running.set(true)
        acceptThread = Thread({ acceptLoop(sock) }, "orbit-wyoming-accept").apply {
            isDaemon = true
            start()
        }
        logger("Wyoming satellite server listening on TCP ${sock.localPort}")
    }

    @Synchronized
    fun stop() {
        running.set(false)
        boundPort = null
        val sock = serverSocket
        serverSocket = null
        runCatching { sock?.close() }
        sessions.forEach { it.closeQuietly() }
        sessions.clear()
        acceptThread?.let { t ->
            if (t !== Thread.currentThread()) runCatching { t.join(500L) }
        }
        acceptThread = null
    }

    /** Starts a live utterance on a running Home Assistant satellite session, or returns null. */
    fun openVoiceStream(wakeWordName: String, replyTimeoutMs: Long = 20_000L): LiveVoiceStream? =
        pinnedSession?.takeIf { it.isSatelliteActive }?.openVoiceStream(wakeWordName, replyTimeoutMs)

    private fun acceptLoop(sock: ServerSocket) {
        while (running.get() && !sock.isClosed) {
            val client = try {
                sock.accept()
            } catch (_: IOException) {
                break
            }
            if (client.inetAddress !in allowedClients || !slots.tryAcquire()) {
                logger("Wyoming connection refused.")
                runCatching { client.close() }
                continue
            }
            val session = SatelliteSession(client)
            sessions.add(session)
            pool.execute {
                try {
                    session.serve()
                } finally {
                    session.closeQuietly()
                    sessions.remove(session)
                    slots.release()
                }
            }
        }
    }

    private companion object {
        const val MAX_SESSIONS = 4
        const val HANDSHAKE_DEADLINE_MS = 10_000L
        const val IDLE_TIMEOUT_MS = 120_000
        const val MAX_EVENTS_PER_SECOND = 1_000
        const val MAX_BYTES_PER_SECOND = 8 * 1024 * 1024
    }

    private inner class SatelliteSession(private val socket: Socket) {
        private val input = BufferedInputStream(socket.getInputStream())
        private val output = BufferedOutputStream(socket.getOutputStream())
        private val writeLock = Any()

        @Volatile
        var isSatelliteActive: Boolean = false
            private set

        private var incomingAudioStream: ByteArrayOutputStream? = null
        private var incomingRate: Int = 22_050
        private var incomingChannels: Int = 1
        private var incomingLimit: Int = 0

        @Volatile
        private var established = false
        private var authenticated = false
        private var windowStartMs = 0L
        private var windowEvents = 0
        private var windowBytes = 0

        @Volatile
        private var activeTurn: WyomingVoiceStream? = null

        fun openVoiceStream(wakeWordName: String, replyTimeoutMs: Long): LiveVoiceStream {
            activeTurn?.cancel()
            val stream = WyomingVoiceStream(wakeWordName, replyTimeoutMs)
            activeTurn = stream
            stream.startSending()
            return stream
        }

        fun serve() {
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = IDLE_TIMEOUT_MS
                deadlines.schedule({ if (!established) closeQuietly() }, HANDSHAKE_DEADLINE_MS, TimeUnit.MILLISECONDS)
                while (running.get() && !socket.isClosed) {
                    val event = WyomingEventCodec.readEvent(input) ?: break
                    if (!withinRate(event)) {
                        logger("Wyoming session exceeded its rate limit.")
                        break
                    }
                    if (!authorize(event)) break
                    established = true
                    handleEvent(event)
                }
            } catch (_: EOFException) {
                // Normal disconnect.
            } catch (err: Exception) {
                if (running.get() && !socket.isClosed) {
                    logger("Wyoming session closed: ${err.javaClass.simpleName}")
                }
            } finally {
                activeTurn?.complete("Home Assistant disconnected")
                if (pinnedSession === this) pinnedSession = null
                if (isSatelliteActive) {
                    isSatelliteActive = false
                    delegate.onSatelliteRunStateChanged(false)
                }
            }
        }

        private fun withinRate(event: WyomingEvent): Boolean {
            val now = System.currentTimeMillis()
            if (now - windowStartMs >= 1_000L) {
                windowStartMs = now
                windowEvents = 0
                windowBytes = 0
            }
            windowEvents++
            windowBytes += event.payload?.size ?: 0
            return windowEvents <= MAX_EVENTS_PER_SECOND && windowBytes <= MAX_BYTES_PER_SECOND
        }

        private fun authorize(event: WyomingEvent): Boolean {
            val expected = authToken ?: return true
            if (authenticated) return true
            if (event.type != "auth") return false
            val given = (event.data["token"] as? JsonPrimitive)?.content.orEmpty()
            authenticated = MessageDigest.isEqual(expected.toByteArray(), given.toByteArray())
            return authenticated
        }

        private fun handleTurnEvent(turn: WyomingVoiceStream, event: WyomingEvent): Boolean {
            val text = event.data["text"]?.jsonPrimitive?.content
            when (event.type) {
                "transcript" -> turn.transcript = text
                "synthesize" -> turn.replyText = text
                "audio-start" -> {
                    val format = WyomingAudioFormat.from(event)
                    if (format == null) {
                        turn.complete("Unsupported reply audio format")
                        return true
                    }
                    turn.replyRateHz = format.rateHz
                    turn.replyChannels = format.channels
                }
                "audio-chunk" -> event.payload?.let { turn.appendReplyAudio(it) }
                "audio-stop", "error" -> Unit
                else -> return false
            }
            turn.accepted = true
            if (event.type == "audio-stop") turn.complete()
            if (event.type == "error") turn.complete(text ?: "Home Assistant pipeline error")
            return true
        }

        private fun handleEvent(event: WyomingEvent) {
            if (event.type == "ping") {
                write(WyomingEvent("pong", event.data))
                return
            }
            if (event.type == "run-satellite") {
                synchronized(sessions) {
                    if (pinnedSession != null && pinnedSession !== this) {
                        closeQuietly()
                        return
                    }
                    pinnedSession = this
                }
            } else if (event.type != "describe" && event.type != "auth" && pinnedSession !== this) {
                return
            }
            val turn = activeTurn
            if (turn != null && handleTurnEvent(turn, event)) return
            when (event.type) {
                "describe" -> write(buildInfoEvent())
                "run-satellite" -> {
                    isSatelliteActive = true
                    delegate.onSatelliteRunStateChanged(true)
                    write(WyomingEvent("satellite-connected"))
                }
                "pause-satellite" -> {
                    isSatelliteActive = false
                    delegate.onSatelliteRunStateChanged(false)
                }
                "transcript" -> {
                    val text = event.data["text"]?.jsonPrimitive?.content.orEmpty()
                    if (text.isNotBlank()) delegate.onTranscriptReceived(text)
                }
                "synthesize" -> {
                    val text = event.data["text"]?.jsonPrimitive?.content.orEmpty()
                    if (text.isNotBlank()) {
                        delegate.onAnnouncementRequested(
                            HaInboundAnnouncement(text = text, sourceLabel = "Wyoming TTS")
                        ) {
                            runCatching { write(WyomingEvent("played")) }
                        }
                    }
                }
                "audio-start" -> {
                    val format = WyomingAudioFormat.from(event)
                    incomingRate = format?.rateHz ?: 22_050
                    incomingChannels = format?.channels ?: 1
                    incomingLimit = format?.maxBytes ?: 0
                    incomingAudioStream = format?.let { ByteArrayOutputStream() }
                }
                "audio-chunk" -> {
                    val bytes = event.payload
                    val buffer = incomingAudioStream
                    if (bytes != null && buffer != null && buffer.size() + bytes.size <= incomingLimit) {
                        buffer.write(bytes)
                    }
                }
                "audio-stop" -> {
                    val pcm = incomingAudioStream?.toByteArray()
                    incomingAudioStream = null
                    if (pcm != null && pcm.isNotEmpty()) {
                        delegate.onTtsPcmReceived(WyomingAudioClip(pcm, incomingRate, incomingChannels)) {
                            runCatching { write(WyomingEvent("played")) }
                        }
                    } else {
                        write(WyomingEvent("played"))
                    }
                }
            }
        }

        inner class WyomingVoiceStream(
            private val wakeWordName: String,
            replyTimeoutMs: Long
        ) : QueuedLiveVoiceStream(replyTimeoutMs) {
            private val format = buildJsonObject {
                put("rate", 16_000)
                put("width", 2)
                put("channels", 1)
            }

            override fun begin(): Boolean {
                write(WyomingEvent("detection", buildJsonObject { put("name", wakeWordName) }))
                write(
                    WyomingEvent(
                        "run-pipeline",
                        buildJsonObject {
                            put("start_stage", "asr")
                            put("end_stage", "tts")
                            put("restart_on_end", false)
                        }
                    )
                )
                write(WyomingEvent("streaming-started"))
                write(WyomingEvent("audio-start", format))
                return true
            }

            override fun sendAudio(pcm: ByteArray) {
                var offset = 0
                while (offset < pcm.size) {
                    val end = minOf(pcm.size, offset + 2048)
                    write(WyomingEvent("audio-chunk", format, pcm.copyOfRange(offset, end)))
                    offset = end
                }
            }

            override fun sendEnd() {
                write(WyomingEvent("audio-stop"))
                write(WyomingEvent("streaming-stopped"))
            }

            override fun sendAbort() = sendEnd()

            override fun onFinished() {
                if (activeTurn === this) activeTurn = null
            }

            override fun playbackFinished() {
                thread(isDaemon = true) { runCatching { write(WyomingEvent("played")) } }
            }
        }

        private fun buildInfoEvent(): WyomingEvent {
            val attribution = buildJsonObject {
                put("name", "Reboot Assistant")
                put("url", "https://github.com/dcuevasa/openbot-satellite-android")
            }
            val data = buildJsonObject {
                put("asr", JsonArray(emptyList()))
                put("tts", JsonArray(emptyList()))
                put("handle", JsonArray(emptyList()))
                put("intent", JsonArray(emptyList()))
                put("wake", JsonArray(emptyList()))
                put(
                    "mic",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("name", "reboot-assistant-mic")
                                put("attribution", attribution)
                                put("installed", true)
                                put("description", "Android 16 kHz mono microphone")
                                put("version", "0.1.0")
                                put(
                                    "mic_format",
                                    buildJsonObject {
                                        put("rate", 16_000)
                                        put("width", 2)
                                        put("channels", 1)
                                    }
                                )
                            }
                        )
                    }
                )
                put(
                    "snd",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("name", "reboot-assistant-speaker")
                                put("attribution", attribution)
                                put("installed", true)
                                put("description", "Android AudioTrack output")
                                put("version", "0.1.0")
                                put(
                                    "snd_format",
                                    buildJsonObject {
                                        put("rate", 22_050)
                                        put("width", 2)
                                        put("channels", 1)
                                    }
                                )
                            }
                        )
                    }
                )
                put(
                    "satellite",
                    buildJsonObject {
                        put("name", friendlyName)
                        put("attribution", attribution)
                        put("installed", true)
                        put("description", "Reboot Assistant voice satellite")
                        put("version", "0.1.0")
                        put("area", delegate.areaName())
                        put("has_vad", true)
                        put("active_wake_words", buildJsonArray { add(JsonPrimitive(delegate.activeWakeWord())) })
                        put("max_active_wake_words", 1)
                        put("supports_trigger", true)
                    }
                )
            }
            return WyomingEvent(type = "info", data = data)
        }

        private fun write(event: WyomingEvent) {
            synchronized(writeLock) {
                WyomingEventCodec.writeEvent(output, event)
            }
        }

        fun closeQuietly() {
            runCatching { socket.close() }
        }
    }
}

/** Reply audio format a peer may declare: 16-bit PCM, 8-48 kHz, mono or stereo, at most 120 s. */
internal data class WyomingAudioFormat(val rateHz: Int, val channels: Int) {
    val maxBytes: Int get() = minOf(8 * 1024 * 1024, rateHz * channels * 2 * 120)

    companion object {
        fun from(event: WyomingEvent): WyomingAudioFormat? {
            fun int(name: String, fallback: Int) =
                event.data[name]?.let { (it as? JsonPrimitive)?.intOrNull ?: -1 } ?: fallback
            val format = WyomingAudioFormat(int("rate", 22_050), int("channels", 1))
            return format.takeIf { it.rateHz in 8_000..48_000 && it.channels in 1..2 && int("width", 2) == 2 }
        }
    }
}

/**
 * Runs one outbound Wyoming operation under an absolute deadline. A per-read timeout alone lets
 * a hostile endpoint keep the connection alive forever, so a watchdog closes the socket.
 */
internal object WyomingOutbound {
    const val MAX_AUDIO_BYTES = 8 * 1024 * 1024
    const val MAX_REPLY_EVENTS = 1_000
    const val MAX_TRANSCRIPT_CHARS = 8_192

    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "orbit-wyoming-watchdog").apply { isDaemon = true }
    }

    // Name resolution cannot be interrupted, so it runs on a small bounded pool we can stop waiting for.
    private val resolver = ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS, SynchronousQueue()) { r ->
        Thread(r, "orbit-wyoming-dns").apply { isDaemon = true }
    }

    private fun resolveWithin(host: String, timeoutMs: Long, resolve: (String) -> InetAddress): InetAddress {
        val lookup = try {
            resolver.submit<InetAddress> { resolve(host) }
        } catch (err: RejectedExecutionException) {
            throw IOException("Too many Wyoming host lookups are still pending.", err)
        }
        return try {
            lookup.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (err: TimeoutException) {
            lookup.cancel(true)
            throw IOException("Wyoming operation exceeded its deadline.", err)
        } catch (err: ExecutionException) {
            throw IOException("Cannot resolve the Wyoming host.", err)
        }
    }

    fun <T> use(
        endpoint: WyomingHostPort,
        deadlineMs: Long,
        resolve: (String) -> InetAddress = InetAddress::getByName,
        block: (InputStream, OutputStream) -> T
    ): T {
        val started = System.nanoTime()
        val address = resolveWithin(endpoint.host, deadlineMs, resolve)
        val remainingMs = (deadlineMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).coerceAtLeast(1L)
        val socket = Socket()
        val expired = AtomicBoolean(false)
        val timer = watchdog.schedule(
            {
                expired.set(true)
                runCatching { socket.close() }
            },
            remainingMs,
            TimeUnit.MILLISECONDS
        )
        try {
            socket.connect(InetSocketAddress(address, endpoint.port), minOf(5_000L, remainingMs).toInt())
            socket.soTimeout = deadlineMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val result = block(BufferedInputStream(socket.getInputStream()), BufferedOutputStream(socket.getOutputStream()))
            if (expired.get()) throw IOException("Wyoming operation exceeded its deadline.")
            return result
        } catch (err: Exception) {
            if (expired.get()) throw IOException("Wyoming operation exceeded its deadline.", err)
            throw err
        } finally {
            timer.cancel(false)
            runCatching { socket.close() }
        }
    }
}

/**
 * Connectivity prober sending Wyoming `describe` and validating `info` reply.
 */
object WyomingEndpointProber {
    suspend fun probe(endpoint: WyomingHostPort, timeoutMs: Long = 4_000L): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val started = System.currentTimeMillis()
            runCatching {
                WyomingOutbound.use(endpoint, timeoutMs) { input, out ->
                    WyomingEventCodec.writeEvent(out, WyomingEvent("describe"))
                    val reply = WyomingEventCodec.readEvent(input)
                    val elapsed = System.currentTimeMillis() - started
                    when (reply?.type) {
                        "info" -> true to "Wyoming ${endpoint.host}:${endpoint.port}: OK info (${elapsed}ms)"
                        null -> false to "Wyoming ${endpoint.host}:${endpoint.port}: EOF"
                        else -> false to "Wyoming ${endpoint.host}:${endpoint.port}: unexpected '${reply.type}'"
                    }
                }
            }.getOrElse { err ->
                false to "Wyoming ${endpoint.host}:${endpoint.port}: FAIL (${err.javaClass.simpleName})"
            }
        }
}

/**
 * Remote Wyoming STT client (`transcribe` -> `audio-start` -> `audio-chunk` -> `audio-stop` -> `transcript`).
 */
class WyomingSttClient(
    private val endpointProvider: () -> WyomingHostPort?,
    private val deadlineMs: Long = 20_000L
) : SttProvider {
    override val providerId: String = "wyoming_stt"
    override val protocol: BackendProtocol = BackendProtocol.WYOMING

    override suspend fun transcribe(pcm16kMono: ByteArray, languageTag: String?): String =
        withContext(Dispatchers.IO) {
            val endpoint = endpointProvider() ?: throw IOException("Wyoming STT endpoint not configured.")
            val clip = WyomingWavHelper.decodeWavOrPcm(pcm16kMono, defaultSampleRateHz = 16_000)
            if (clip.pcm16Le.size > WyomingOutbound.MAX_AUDIO_BYTES) throw IOException("Utterance too large.")
            WyomingOutbound.use(endpoint, deadlineMs) { input, out ->
                val format = buildJsonObject {
                    put("rate", clip.sampleRateHz)
                    put("width", 2)
                    put("channels", clip.channels)
                }
                val transcribeData = buildJsonObject {
                    if (!languageTag.isNullOrBlank()) put("language", languageTag)
                }
                WyomingEventCodec.writeEvent(out, WyomingEvent("transcribe", data = transcribeData))
                WyomingEventCodec.writeEvent(out, WyomingEvent("audio-start", data = format))
                var off = 0
                while (off < clip.pcm16Le.size) {
                    val end = minOf(clip.pcm16Le.size, off + 2048)
                    WyomingEventCodec.writeEvent(
                        out,
                        WyomingEvent("audio-chunk", data = format, payload = clip.pcm16Le.copyOfRange(off, end))
                    )
                    off = end
                }
                WyomingEventCodec.writeEvent(out, WyomingEvent("audio-stop"))

                var received = 0L
                repeat(WyomingOutbound.MAX_REPLY_EVENTS) {
                    val ev = WyomingEventCodec.readEvent(input)
                        ?: throw IOException("Wyoming STT closed before transcript.")
                    received += (ev.payload?.size ?: 0) + ev.data.toString().toByteArray(Charsets.UTF_8).size
                    if (received > WyomingOutbound.MAX_AUDIO_BYTES) throw IOException("Wyoming STT reply too large.")
                    if (ev.type == "transcript") {
                        val text = ev.data["text"]?.jsonPrimitive?.content.orEmpty()
                        return@use text.take(WyomingOutbound.MAX_TRANSCRIPT_CHARS)
                    }
                }
                throw IOException("Wyoming STT sent too many events without a transcript.")
            }
        }
}

/**
 * Remote Wyoming TTS client (`synthesize` -> `audio-start` -> `audio-chunk`* -> `audio-stop` -> WAV).
 */
class WyomingTtsClient(
    private val endpointProvider: () -> WyomingHostPort?,
    private val deadlineMs: Long = 30_000L
) : TtsProvider {
    override val providerId: String = "wyoming_tts"
    override val protocol: BackendProtocol = BackendProtocol.WYOMING

    override suspend fun synthesizePcm(text: String, voiceId: String?): ByteArray =
        withContext(Dispatchers.IO) {
            val endpoint = endpointProvider() ?: throw IOException("Wyoming TTS endpoint not configured.")
            WyomingOutbound.use(endpoint, deadlineMs) { input, out ->
                val data = buildJsonObject {
                    put("text", text)
                    if (!voiceId.isNullOrBlank()) {
                        put("voice", buildJsonObject { put("name", voiceId) })
                    }
                }
                WyomingEventCodec.writeEvent(out, WyomingEvent("synthesize", data = data))

                var format: WyomingAudioFormat? = null
                val pcmOut = ByteArrayOutputStream()
                while (true) {
                    val ev = WyomingEventCodec.readEvent(input) ?: break
                    when (ev.type) {
                        "audio-start" -> {
                            if (format != null) throw IOException("Wyoming TTS sent a second audio-start.")
                            format = WyomingAudioFormat.from(ev)
                                ?: throw IOException("Unsupported Wyoming TTS audio format.")
                        }
                        "audio-chunk" -> ev.payload?.let {
                            val limit = format?.maxBytes ?: throw IOException("Wyoming TTS audio before audio-start.")
                            if (pcmOut.size() + it.size > limit) {
                                throw IOException("Wyoming TTS audio exceeded its limit.")
                            }
                            pcmOut.write(it)
                        }
                        "audio-stop" -> break
                    }
                }
                val pcm = pcmOut.toByteArray()
                val declared = format
                if (pcm.isEmpty() || declared == null) ByteArray(0)
                else WyomingWavHelper.encodePcm16MonoWav(pcm, declared.rateHz, declared.channels)
            }
        }
}
