package ai.openbot.satellite.core.contracts

/**
 * Streaming callback invoked progressively as remote LLM/Gateway text chunks arrive.
 */
fun interface AgentDeltaConsumer {
    fun onTextDelta(delta: String, accumulated: String)
}

/**
 * Extension of [ConversationAgent] supporting SSE or WebSocket token streaming.
 */
interface StreamingConversationAgent : ConversationAgent {
    suspend fun streamUtterance(
        utterance: String,
        sessionId: String,
        onDelta: AgentDeltaConsumer = AgentDeltaConsumer { _, _ -> }
    ): String
}

enum class GatewayLinkState(val defaultLabel: String) {
    DISABLED_LOCAL_ONLY("Local M3"),
    READY_UNCONFIGURED("Hub Unset"),
    CONNECTING("Connecting…"),
    CONNECTED("Gateway Live"),
    RECONNECTING_BACKOFF("Reconnecting…"),
    AUTH_ERROR("Auth Error"),
    OFFLINE_DEGRADED("Offline • Local")
}

data class GatewayForecastSlot(
    val timeLabel: String,
    val tempCelsius: Int,
    val iconName: String = "PARTLY_CLOUDY"
)

data class GatewayWeatherPayload(
    val location: String,
    val currentTempCelsius: Int,
    val conditionLabel: String,
    val highCelsius: Int? = null,
    val lowCelsius: Int? = null,
    val iconName: String = "PARTLY_CLOUDY",
    val forecast: List<GatewayForecastSlot> = emptyList()
)

data class GatewayAgendaItemPayload(
    val timeLabel: String,
    val title: String,
    val relativeLabel: String = ""
)

data class GatewayPinboardPayload(
    val slotId: String? = null,
    val title: String,
    val badge: String = "Gateway",
    val body: String,
    val accentBorder: Boolean = false
)

sealed interface GatewayInboundEvent {
    data class Announce(
        val corrId: String,
        val text: String,
        val title: String? = null,
        val openMicForReply: Boolean = false
    ) : GatewayInboundEvent

    data class CancelTurn(
        val corrId: String?
    ) : GatewayInboundEvent

    data class WidgetPush(
        val weather: GatewayWeatherPayload? = null,
        val agenda: List<GatewayAgendaItemPayload>? = null,
        val pinboard: GatewayPinboardPayload? = null
    ) : GatewayInboundEvent
}
