package ai.openbot.satellite.feature.ha

/**
 * Setting keys persisted inside `AmbientUiPreferences.moduleSettings` for optional M5
 * Home Assistant & Wyoming integration. Secrets are strictly excluded and kept in
 * Android Keystore-backed storage via [HaSecretKeys].
 */
object HaSettingKeys {
    const val ENABLED = "ha.enabled"
    const val WS_URL = "ha.wsUrl"
    const val ASSIST_FAST_PATH_ENABLED = "ha.assistFastPathEnabled"
    const val SHOW_ENTITY_TILES = "ha.showEntityTilesCard"
    const val ESPHOME_ENABLED = "ha.esphomeEnabled"
    const val ESPHOME_PORT = "ha.esphomePort"
    const val REQUIRE_NOISE_PSK = "ha.requireNoiseEncryption"
    const val WYOMING_SATELLITE_ENABLED = "ha.wyomingSatelliteEnabled"
    const val WYOMING_SATELLITE_PORT = "ha.wyomingSatellitePort"
    const val MDNS_ENABLED = "ha.mdnsEnabled"
    const val WYOMING_STT_ENDPOINT = "ha.wyomingSttEndpoint"
    const val WYOMING_TTS_ENDPOINT = "ha.wyomingTtsEndpoint"
    const val VOICE_STREAMING_ENABLED = "ha.voiceStreamingEnabled"
    const val WYOMING_ALLOWED_CLIENTS = "ha.wyomingAllowedClients"
    const val ALLOW_INSECURE_LOCAL = "ha.allowInsecureLocal"
}

/**
 * Keystore secret slot identifiers for Home Assistant credentials.
 * Matches `SecretKeys` in `:feature:protocol-openbot` without introducing a cross-feature dependency.
 */
object HaSecretKeys {
    const val HA_ACCESS_TOKEN = "secret.haAccessToken"
    const val HA_NOISE_PSK = "secret.haNoisePsk"
    const val HA_WYOMING_TOKEN = "secret.haWyomingToken"
}

/**
 * Pure-Kotlin non-secret settings for optional Home Assistant, ESPHome Native API,
 * and Wyoming integration. Disabled by default so standalone OpenBot mode remains untouched.
 */
data class HaIntegrationSettings(
    val enabled: Boolean = false,
    val wsUrl: String = "",
    val assistFastPathEnabled: Boolean = true,
    val showEntityTilesCard: Boolean = false,
    val esphomeEnabled: Boolean = true,
    val esphomePort: Int = DEFAULT_ESPHOME_PORT,
    val requireNoiseEncryption: Boolean = true,
    val wyomingSatelliteEnabled: Boolean = false,
    val wyomingSatellitePort: Int = DEFAULT_WYOMING_SATELLITE_PORT,
    val mdnsEnabled: Boolean = false,
    val wyomingSttEndpoint: String = "",
    val wyomingTtsEndpoint: String = "",
    val voiceStreamingEnabled: Boolean = false,
    val wyomingAllowedClients: String = "",
    val allowInsecureLocal: Boolean = false
) {
    override fun toString(): String =
        "HaIntegrationSettings(enabled=$enabled, wsConfigured=${wsUrl.isNotBlank()}, " +
            "assistFastPath=$assistFastPathEnabled, showEntityTiles=$showEntityTilesCard, " +
            "esphomeEnabled=$esphomeEnabled, esphomePort=$esphomePort, requireNoise=$requireNoiseEncryption, " +
            "wyomingSatelliteEnabled=$wyomingSatelliteEnabled, wyomingPort=$wyomingSatellitePort, " +
            "mdnsEnabled=$mdnsEnabled, wyomingSttConfigured=${wyomingSttEndpoint.isNotBlank()}, " +
            "wyomingTtsConfigured=${wyomingTtsEndpoint.isNotBlank()}, voiceStreaming=$voiceStreamingEnabled, insecureLocal=$allowInsecureLocal)"

    /** Hosts allowed to reach the Wyoming satellite: the explicit list, else the HA URL host. */
    fun wyomingAllowedHosts(): List<String> {
        val explicit = wyomingAllowedClients.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (explicit.isNotEmpty()) return explicit
        val url = wsUrl.trim()
        if (url.isEmpty()) return emptyList()
        val withScheme = if ("://" in url) url else "wss://$url"
        val host = runCatching { java.net.URI(withScheme).host }.getOrNull()
        return listOfNotNull(host?.trim('[', ']'))
    }

    companion object {
        const val DEFAULT_ESPHOME_PORT = 6053
        const val DEFAULT_WYOMING_SATELLITE_PORT = 10700

        fun fromModuleSettings(map: Map<String, String>): HaIntegrationSettings {
            val espPort = map[HaSettingKeys.ESPHOME_PORT]?.trim()?.toIntOrNull()
                ?.takeIf { it in 1024..65535 } ?: DEFAULT_ESPHOME_PORT
            val wyPort = map[HaSettingKeys.WYOMING_SATELLITE_PORT]?.trim()?.toIntOrNull()
                ?.takeIf { it in 1024..65535 } ?: DEFAULT_WYOMING_SATELLITE_PORT
            return HaIntegrationSettings(
                enabled = map[HaSettingKeys.ENABLED]?.toBooleanStrictOrNull() ?: false,
                wsUrl = map[HaSettingKeys.WS_URL]?.trim().orEmpty(),
                assistFastPathEnabled = map[HaSettingKeys.ASSIST_FAST_PATH_ENABLED]?.toBooleanStrictOrNull() ?: true,
                showEntityTilesCard = map[HaSettingKeys.SHOW_ENTITY_TILES]?.toBooleanStrictOrNull() ?: false,
                esphomeEnabled = map[HaSettingKeys.ESPHOME_ENABLED]?.toBooleanStrictOrNull() ?: true,
                esphomePort = espPort,
                requireNoiseEncryption = map[HaSettingKeys.REQUIRE_NOISE_PSK]?.toBooleanStrictOrNull() ?: true,
                wyomingSatelliteEnabled = map[HaSettingKeys.WYOMING_SATELLITE_ENABLED]?.toBooleanStrictOrNull() ?: false,
                wyomingSatellitePort = wyPort,
                mdnsEnabled = map[HaSettingKeys.MDNS_ENABLED]?.toBooleanStrictOrNull() ?: false,
                wyomingSttEndpoint = map[HaSettingKeys.WYOMING_STT_ENDPOINT]?.trim().orEmpty(),
                wyomingTtsEndpoint = map[HaSettingKeys.WYOMING_TTS_ENDPOINT]?.trim().orEmpty(),
                voiceStreamingEnabled = map[HaSettingKeys.VOICE_STREAMING_ENABLED]?.toBooleanStrictOrNull() ?: false,
                wyomingAllowedClients = map[HaSettingKeys.WYOMING_ALLOWED_CLIENTS]?.trim().orEmpty(),
                allowInsecureLocal = map[HaSettingKeys.ALLOW_INSECURE_LOCAL]?.toBooleanStrictOrNull() ?: false
            )
        }
    }
}
