package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.BackendProtocol

/**
 * Primary standalone transport contract for OpenBot Gateway (Tailscale WebSocket, TLS 1.3)
 * and OpenAI-compatible REST/SSE backend delegation. Concrete OkHttp adapters land in Milestone M4.
 */
data class GatewayConnectionConfig(
    val endpointUrl: String,
    val protocol: BackendProtocol,
    val heartbeatIntervalSec: Int = 25,
    val reconnectMaxBackoffSec: Int = 60
)

interface OpenBotGatewayTransport {
    suspend fun connect(config: GatewayConnectionConfig)
    suspend fun disconnect()
    fun isConnected(): Boolean
}
