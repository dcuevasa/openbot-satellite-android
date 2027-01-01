package ai.openbot.satellite.feature.ha

import ai.openbot.satellite.core.contracts.HaAssistOutcome
import ai.openbot.satellite.core.contracts.HaEntityTileState
import ai.openbot.satellite.core.contracts.HaInboundAnnouncement
import ai.openbot.satellite.core.contracts.HaIntegrationLinkState
import ai.openbot.satellite.core.contracts.LiveVoiceStream
import ai.openbot.satellite.feature.ha.esphome.proto.MediaPlayerCommand
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Optional, modular Home Assistant and local voice protocol adapters (disabled by default until HA is deployed):
 * - ESPHome Native API (`_esphomelib._tcp.local.`, TCP 6053) using MIT `api.proto` schema + Noise `NNpsk0`
 * - Wyoming (`_wyoming._tcp.local.`, TCP 10700) JSONL + raw PCM client/satellite adapter
 * - HA WebSocket API (`/api/websocket`) for live `HA_ENTITY_TILES` & Tier-1 Assist fast path
 */
enum class HaDiscoveryServiceType(val mdnsService: String, val defaultPort: Int) {
    ESPHOME_NATIVE("_esphomelib._tcp.", 6053),
    WYOMING("_wyoming._tcp.", 10700)
}

data class HaDiscoveryAdvertisement(
    val nodeName: String,
    val friendlyName: String,
    val serviceType: HaDiscoveryServiceType,
    val port: Int = serviceType.defaultPort,
    val macAddressPlaceholder: String,
    val txtAttributes: Map<String, String> = emptyMap()
)

interface HaDiscoveryPublisher {
    fun startAdvertising(advertisement: HaDiscoveryAdvertisement)
    fun stopAdvertising()
    fun activeAdvertisements(): List<HaDiscoveryAdvertisement> = emptyList()
}

/**
 * Android `NsdManager` + `WifiManager.MulticastLock` publisher for ESPHome & Wyoming mDNS discovery.
 * Strictly holds zero locks and registers zero services until [startAdvertising] is called.
 */
class AndroidHaMdnsPublisher(context: Context) : HaDiscoveryPublisher {
    private val appContext = context.applicationContext
    private val nsdManager: NsdManager? = appContext.getSystemService(NsdManager::class.java)
    private val wifiManager: WifiManager? = appContext.getSystemService(WifiManager::class.java)
    private val activeListeners = CopyOnWriteArrayList<NsdManager.RegistrationListener>()
    private val activeRecords = CopyOnWriteArrayList<HaDiscoveryAdvertisement>()

    @Volatile
    private var multicastLock: WifiManager.MulticastLock? = null

    @Synchronized
    override fun startAdvertising(advertisement: HaDiscoveryAdvertisement) {
        val nsd = nsdManager ?: return
        ensureMulticastLockHeld()
        val info = NsdServiceInfo().apply {
            serviceName = advertisement.nodeName
            serviceType = advertisement.serviceType.mdnsService
            port = advertisement.port
            advertisement.txtAttributes.forEach { (k, v) ->
                setAttribute(k, v)
            }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
        }
        runCatching {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            activeListeners.add(listener)
            activeRecords.add(advertisement)
        }
    }

    @Synchronized
    override fun stopAdvertising() {
        val nsd = nsdManager
        if (nsd != null) {
            activeListeners.forEach { listener ->
                runCatching { nsd.unregisterService(listener) }
            }
        }
        activeListeners.clear()
        activeRecords.clear()
        releaseMulticastLock()
    }

    override fun activeAdvertisements(): List<HaDiscoveryAdvertisement> = activeRecords.toList()

    private fun ensureMulticastLockHeld() {
        if (multicastLock?.isHeld == true) return
        runCatching {
            val lock = wifiManager?.createMulticastLock("openbot-orbit-ha-mdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }
    }

    private fun releaseMulticastLock() {
        val lock = multicastLock
        multicastLock = null
        runCatching {
            if (lock?.isHeld == true) lock.release()
        }
    }
}

/**
 * Pure-Kotlin coordinator owning the optional ESPHome Native API server, Wyoming satellite server,
 * Wyoming STT/TTS clients, HA WebSocket client, and mDNS publisher.
 *
 * Zero sockets, zero threads, zero multicast locks, and zero network requests are created on construction
 * or whenever [HaIntegrationSettings.enabled] is `false`.
 */
class HaProtocolCoordinator(
    httpClient: OkHttpClient,
    private val secretGetter: (String) -> String?,
    private val knownSecretsProvider: () -> Collection<String>,
    private val discoveryPublisher: HaDiscoveryPublisher? = null,
    private val onStatusChanged: (HaIntegrationLinkState, String) -> Unit = { _, _ -> },
    private val onEntitiesChanged: (HaIntegrationLinkState, Map<String, HaEntityTileState>) -> Unit = { _, _ -> },
    private val onAnnouncementRequested: (HaInboundAnnouncement, (Boolean) -> Unit) -> Unit = { _, done -> done(true) },
    private val onTtsPcmReceived: (WyomingAudioClip, () -> Unit) -> Unit = { _, done -> done() },
    private val onMicMuteCommand: (Boolean) -> Unit = {},
    private val onNightDimCommand: (Boolean) -> Unit = {},
    private val onActiveWakeWordChanged: (String) -> Unit = {},
    private val deviceStateProvider: () -> EspHomeServerDeviceState = { EspHomeServerDeviceState() },
    private val roomLabelProvider: () -> String = { "ASSISTANT" },
    private val logger: (String) -> Unit = {}
) {
    private val baseHttpClient = httpClient

    @Volatile
    private var currentSettings: HaIntegrationSettings = HaIntegrationSettings()

    @Volatile
    private var currentLinkState: HaIntegrationLinkState = HaIntegrationLinkState.DISABLED

    @Volatile
    private var currentDetail: String = "Disabled (0 sockets / 0 mDNS)"

    private val espHomeServer = EspHomeNativeApiServer(
        delegate = object : EspHomeSatelliteDelegate {
            override fun currentDeviceState(): EspHomeServerDeviceState = deviceStateProvider()
            override fun onMicMuteCommand(muted: Boolean) = this@HaProtocolCoordinator.onMicMuteCommand(muted)
            override fun onNightDimCommand(dimmed: Boolean) = this@HaProtocolCoordinator.onNightDimCommand(dimmed)
            override fun onActiveWakeWordChanged(wakeWordId: String) =
                this@HaProtocolCoordinator.onActiveWakeWordChanged(wakeWordId)
            override fun onAnnouncementRequested(
                announcement: HaInboundAnnouncement,
                onFinished: (Boolean) -> Unit
            ) = this@HaProtocolCoordinator.onAnnouncementRequested(announcement, onFinished)
            override fun onMediaCommand(command: MediaPlayerCommand?, mediaUrl: String?, isAnnouncement: Boolean) {
                if (!mediaUrl.isNullOrBlank()) {
                    this@HaProtocolCoordinator.onAnnouncementRequested(
                        HaInboundAnnouncement(text = "", mediaUrl = mediaUrl, sourceLabel = "HA Media")
                    ) {}
                }
            }
        },
        logger = logger
    )

    private val wyomingServer = WyomingSatelliteServer(
        delegate = object : WyomingSatelliteDelegate {
            override fun areaName(): String = roomLabelProvider()
            override fun activeWakeWord(): String = deviceStateProvider().activeWakeWordId
            override fun onAnnouncementRequested(announcement: HaInboundAnnouncement, onFinished: () -> Unit) {
                this@HaProtocolCoordinator.onAnnouncementRequested(announcement) { onFinished() }
            }
            override fun onTtsPcmReceived(clip: WyomingAudioClip, onFinished: () -> Unit) {
                this@HaProtocolCoordinator.onTtsPcmReceived(clip, onFinished)
            }
        },
        logger = logger
    )

    private val haWsClient: HaWebSocketClient = HaWebSocketClient(
        baseHttpClient = baseHttpClient,
        accessTokenProvider = { secretGetter(HaSecretKeys.HA_ACCESS_TOKEN) },
        knownSecretsProvider = knownSecretsProvider,
        onStateChanged = { state, detail ->
            if (currentSettings.enabled) {
                val safeDetail = HaCredentialScrubber.redact(detail, knownSecretsProvider())
                updateState(state, safeDetail.ifBlank { state.defaultLabel })
            }
        },
        onEntitiesUpdated = { map ->
            if (currentSettings.enabled) {
                onEntitiesChanged(haWsClient.currentLinkState(), map)
            }
        }
    )

    val wyomingSttClient = WyomingSttClient(
        endpointProvider = {
            if (!currentSettings.enabled) null
            else WyomingHostPort.parse(currentSettings.wyomingSttEndpoint, defaultPort = 10300)
        }
    )

    val wyomingTtsClient = WyomingTtsClient(
        endpointProvider = {
            if (!currentSettings.enabled) null
            else WyomingHostPort.parse(currentSettings.wyomingTtsEndpoint, defaultPort = 10200)
        }
    )

    val boundEspHomePort: Int?
        get() = espHomeServer.boundPort

    val boundWyomingPort: Int?
        get() = wyomingServer.boundPort

    fun linkState(): HaIntegrationLinkState = currentLinkState
    fun statusDetail(): String = currentDetail
    fun isHaWsConnected(): Boolean = currentSettings.enabled && haWsClient.isConnected()
    fun hasEspHomeVoiceSubscriber(): Boolean = currentSettings.enabled && espHomeServer.hasVoiceSubscriber()
    fun currentEntities(): Map<String, HaEntityTileState> = haWsClient.currentEntities()

    private val mediaFetcher = HaMediaFetcher(baseHttpClient)

    /** Bounded WAV from the configured Home Assistant origin, or null. Blocking. */
    fun fetchMedia(url: String): ByteArray? {
        val settings = currentSettings
        if (!settings.enabled) return null
        return mediaFetcher.fetch(url, settings.wsUrl, settings.allowInsecureLocal)
    }

    /** Live mic streaming: ESPHome first, then Wyoming. Null keeps the turn on the normal path. */
    fun openLiveVoiceStream(wakeWordPhrase: String): LiveVoiceStream? {
        if (!currentSettings.enabled || !currentSettings.voiceStreamingEnabled) return null
        return espHomeServer.openVoiceStream(wakeWordPhrase) ?: wyomingServer.openVoiceStream(wakeWordPhrase)
    }
    fun activeAdvertisements(): List<HaDiscoveryAdvertisement> = discoveryPublisher?.activeAdvertisements().orEmpty()

    @Synchronized
    fun applySettings(
        settings: HaIntegrationSettings,
        nodeName: String = "reboot-assistant",
        friendlyName: String = "Reboot Assistant",
        roomLabel: String = "ASSISTANT",
        macAddress: String = "02:00:00:00:00:01"
    ) {
        currentSettings = settings
        if (!settings.enabled) {
            stopAll()
            updateState(HaIntegrationLinkState.DISABLED, "Disabled (0 sockets / 0 mDNS)")
            onEntitiesChanged(HaIntegrationLinkState.DISABLED, emptyMap())
            return
        }

        val noisePsk = secretGetter(HaSecretKeys.HA_NOISE_PSK)
        val statusParts = mutableListOf<String>()

        // 1. ESPHome Native API server (optional TCP 6053)
        if (settings.esphomeEnabled) {
            val started = runCatching {
                espHomeServer.start(
                    port = settings.esphomePort,
                    nodeName = nodeName,
                    friendlyName = friendlyName,
                    roomLabel = roomLabel,
                    macAddress = macAddress,
                    requireNoiseEncryption = settings.requireNoiseEncryption,
                    noisePskBase64 = noisePsk
                )
            }.onFailure { err ->
                val safe = HaCredentialScrubber.redact(err.message ?: err.javaClass.simpleName, knownSecretsProvider())
                logger("ESPHome server not started: $safe")
                statusParts.add("ESPHome paused ($safe)")
                espHomeServer.stop()
            }.isSuccess
            if (started) {
                statusParts.add("ESPHome:${espHomeServer.boundPort}${if (settings.requireNoiseEncryption) " (Noise)" else " (plain)"}")
            }
        } else {
            espHomeServer.stop()
        }

        // 2. Wyoming satellite server (optional TCP 10700)
        if (settings.wyomingSatelliteEnabled) {
            // applySettings runs off the main thread, so resolving host names here is allowed.
            val allowed = settings.wyomingAllowedHosts()
                .flatMap { host -> runCatching { InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList()) }
                .toSet()
            runCatching {
                wyomingServer.start(
                    port = settings.wyomingSatellitePort,
                    allowedClients = allowed,
                    friendlyName = friendlyName,
                    bindAddress = HaNetworkPolicy.vpnAddress() ?: InetAddress.getByName("127.0.0.1"),
                    authToken = secretGetter(HaSecretKeys.HA_WYOMING_TOKEN)
                )
                statusParts.add("Wyoming:${wyomingServer.boundPort}")
            }.onFailure { err ->
                logger("Wyoming server not started: ${err.javaClass.simpleName}")
                statusParts.add(if (allowed.isEmpty()) "Wyoming paused (no allowed HA host)" else "Wyoming error")
                wyomingServer.stop()
            }
        } else {
            wyomingServer.stop()
        }

        // 3. mDNS discovery publisher
        discoveryPublisher?.stopAdvertising()
        if (settings.mdnsEnabled && discoveryPublisher != null) {
            val cleanMac = macAddress.replace(":", "").lowercase()
            espHomeServer.boundPort?.let { port ->
                val txt = linkedMapOf(
                    "version" to "2026.1.0",
                    "mac" to cleanMac,
                    "platform" to "ANDROID",
                    "board" to "reboot-assistant"
                )
                if (!noisePsk.isNullOrBlank()) {
                    txt["api_encryption"] = NoiseNNpsk0Handshake.PROTOCOL_NAME
                }
                discoveryPublisher.startAdvertising(
                    HaDiscoveryAdvertisement(
                        nodeName = nodeName,
                        friendlyName = friendlyName,
                        serviceType = HaDiscoveryServiceType.ESPHOME_NATIVE,
                        port = port,
                        macAddressPlaceholder = macAddress,
                        txtAttributes = txt
                    )
                )
            }
        }


        // 4. HA WebSocket API client
        if (settings.wsUrl.isNotBlank()) {
            haWsClient.connect(settings.wsUrl, settings.allowInsecureLocal)
        } else {
            haWsClient.disconnect(HaIntegrationLinkState.READY_UNCONFIGURED, statusParts.joinToString(" • ").ifBlank { "HA WS unset" })
        }

        val summary = statusParts.joinToString(" • ").ifBlank { "HA Enabled" }
        if (settings.wsUrl.isBlank()) {
            updateState(
                if (espHomeServer.isRunning() || wyomingServer.isRunning()) HaIntegrationLinkState.CONNECTED else HaIntegrationLinkState.READY_UNCONFIGURED,
                summary
            )
        } else {
            currentDetail = summary
        }
    }

    fun pushDeviceStates() {
        if (currentSettings.enabled) {
            espHomeServer.pushCurrentStates()
        }
    }

    fun callEntityAction(entityId: String, currentIsOn: Boolean): Boolean =
        if (currentSettings.enabled) haWsClient.callEntityAction(entityId, currentIsOn) else false

    suspend fun runAssistFastPath(utterance: String, conversationId: String? = null): HaAssistOutcome =
        if (currentSettings.enabled && currentSettings.assistFastPathEnabled && haWsClient.isConnected()) {
            haWsClient.runAssistFastPath(utterance, conversationId)
        } else {
            HaAssistOutcome.Escalate("ha_assist_disabled")
        }

    suspend fun transcribeViaWyoming(wavOrPcm: ByteArray, languageTag: String? = null): String =
        wyomingSttClient.transcribe(wavOrPcm, languageTag)

    suspend fun synthesizeViaWyoming(text: String, voiceId: String? = null): ByteArray =
        wyomingTtsClient.synthesizePcm(text, voiceId)

    suspend fun testHaConnections(): Pair<Boolean, List<String>> {
        val s = currentSettings
        if (!s.enabled) {
            return true to listOf("Home Assistant: Disabled (0 active sockets / 0 mDNS)")
        }
        val details = mutableListOf<String>()
        var allOk = true

        if (s.wsUrl.isNotBlank()) {
            val (ok, msg) = HaWebSocketClient.probeConnection(
                httpClient = baseHttpClient,
                rawUrl = s.wsUrl,
                accessToken = secretGetter(HaSecretKeys.HA_ACCESS_TOKEN),
                knownSecrets = knownSecretsProvider(),
                allowInsecureLocal = s.allowInsecureLocal
            )
            details.add(msg)
            if (!ok) allOk = false
        }

        if (s.esphomeEnabled) {
            val port = espHomeServer.boundPort
            val pskOk = !s.requireNoiseEncryption ||
                runCatching { NoiseNNpsk0Handshake.decodeNoisePsk(secretGetter(HaSecretKeys.HA_NOISE_PSK)) }.isSuccess
            if (port != null && pskOk) {
                details.add("ESPHome TCP $port: OK (${if (s.requireNoiseEncryption) "Noise NNpsk0" else "plaintext"})")
            } else {
                allOk = false
                details.add(
                    if (!pskOk) "ESPHome: FAIL invalid/missing 32-byte Noise PSK"
                    else "ESPHome: FAIL listener not running"
                )
            }
        }

        if (s.wyomingSatelliteEnabled) {
            val port = wyomingServer.boundPort
            if (port != null) {
                details.add("Wyoming TCP $port: OK (satellite listening)")
            } else {
                allOk = false
                details.add("Wyoming: FAIL satellite listener not running")
            }
        }

        WyomingHostPort.parse(s.wyomingSttEndpoint, 10300)?.let { ep ->
            val (ok, msg) = WyomingEndpointProber.probe(ep)
            details.add("STT $msg")
            if (!ok) allOk = false
        }
        WyomingHostPort.parse(s.wyomingTtsEndpoint, 10200)?.let { ep ->
            val (ok, msg) = WyomingEndpointProber.probe(ep)
            details.add("TTS $msg")
            if (!ok) allOk = false
        }

        if (details.isEmpty()) {
            allOk = false
            details.add("HA enabled but no HA URL or protocol server configured.")
        }
        return allOk to details
    }

    @Synchronized
    fun stopAll() {
        discoveryPublisher?.stopAdvertising()
        espHomeServer.stop()
        wyomingServer.stop()
        haWsClient.disconnect(HaIntegrationLinkState.DISABLED, "Disabled")
    }

    private fun updateState(state: HaIntegrationLinkState, detail: String) {
        currentLinkState = state
        currentDetail = detail
        onStatusChanged(state, detail)
    }
}
