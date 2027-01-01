package ai.openbot.satellite.core.contracts

/**
 * Runtime link state for the optional Home Assistant integration (`:feature:protocol-ha`).
 * Always defaults to [DISABLED] until explicitly enabled by the user.
 */
enum class HaIntegrationLinkState(val defaultLabel: String) {
    DISABLED("HA Disabled"),
    READY_UNCONFIGURED("HA Unset"),
    CONNECTING("HA Connecting…"),
    CONNECTED("HA Live"),
    AUTH_ERROR("HA Auth Error"),
    OFFLINE_DEGRADED("HA Offline")
}

/**
 * Live entity tile snapshot streamed over Home Assistant WebSocket (`/api/websocket`)
 * for rendering inside `HA_ENTITY_TILES` ambient cards.
 */
data class HaEntityTileState(
    val entityId: String,
    val friendlyName: String,
    val stateLabel: String,
    val isOn: Boolean,
    val domain: String = entityId.substringBefore('.', "switch")
)

/**
 * Result of running a deterministic Tier-1 Home Assistant Assist fast path
 * (`assist_pipeline/run`) ahead of Tier-2 OpenBot Gateway / LLM escalation.
 */
sealed interface HaAssistOutcome {
    data class Handled(
        val replyText: String,
        val conversationId: String? = null
    ) : HaAssistOutcome

    data class Escalate(
        val reason: String
    ) : HaAssistOutcome
}

/**
 * Inbound announcement or media-playback prompt pushed by Home Assistant
 * (ESPHome Native API `VoiceAssistantAnnounceRequest` / `MediaPlayerCommandRequest`,
 * or Wyoming `synthesize`).
 */
data class HaInboundAnnouncement(
    val text: String,
    val mediaUrl: String? = null,
    val preannounceMediaUrl: String? = null,
    val startConversation: Boolean = false,
    val sourceLabel: String = "HA Announce"
)
