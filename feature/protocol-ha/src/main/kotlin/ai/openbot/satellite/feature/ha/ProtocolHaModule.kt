package ai.openbot.satellite.feature.ha

/**
 * Optional, modular Home Assistant and local voice protocol adapters (disabled by default until HA is deployed):
 * - ESPHome Native API (`_esphomelib._tcp.local.`, TCP 6053) using MIT `api.proto` schema
 * - Wyoming (`_wyoming._tcp.local.`) JSONL + raw PCM client/satellite adapter
 * - HA WebSocket API (`/api/websocket`) for idle widget entity subscriptions & Assist pipeline
 *
 * Concrete network adapters land in Milestone M5.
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
    val macAddressPlaceholder: String
)

interface HaDiscoveryPublisher {
    fun startAdvertising(advertisement: HaDiscoveryAdvertisement)
    fun stopAdvertising()
}
