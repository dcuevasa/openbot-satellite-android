package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.CleartextPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Why a setup code, file or field was refused; [message] is the user-facing copy. */
enum class PairingError(val message: String) {
    INVALID("This isn't a valid Orbit setup code. Scan another code or import a config file."),
    UNSUPPORTED_VERSION("This setup code uses an unsupported version. Ask for a version 1 Orbit config."),
    EXPIRED("This setup code has expired. Ask for a current code or config."),
    CLEARTEXT(
        "This unencrypted address isn't on a permitted local network. Use HTTPS/WSS or a loopback, " +
            "private-LAN, link-local, ULA, or Tailscale address."
    ),
    INVALID_URL("Enter a valid absolute Gateway/API URL using the supported protocol."),
    INVALID_TOKEN("Enter a bearer token without spaces or line breaks."),
    UNSUPPORTED_KIND("This config includes an endpoint type not supported yet. Use a Gateway and optional API endpoint.")
}

data class PairingConfig(val name: String?, val gatewayUrl: String, val apiUrl: String?) {
    val cleartext: Boolean
        get() = CleartextPolicy.isCleartext(gatewayUrl) || apiUrl?.let(CleartextPolicy::isCleartext) == true

    // Query strings can carry secrets, so URLs never reach logs through toString.
    override fun toString() = "PairingConfig(api=${apiUrl != null}, cleartext=$cleartext)"
}

sealed interface PairingResult {
    data class Valid(val config: PairingConfig) : PairingResult
    data class Rejected(val error: PairingError) : PairingResult
}

/** Parses the version 1 pairing JSON. The input is untrusted and never carries a credential. */
object PairingConfigParser {
    const val MAX_QR_BYTES = 8 * 1024
    const val MAX_FILE_BYTES = 64 * 1024
    private const val MAX_DEPTH = 8
    private val CREDENTIAL_NAMES = setOf(
        "token", "bearertoken", "authorization", "accesstoken", "access_token", "apikey", "api_key",
        "password", "secret", "key"
    )

    fun parse(bytes: ByteArray, maxBytes: Int = MAX_FILE_BYTES, now: Instant = Instant.now()): PairingResult {
        if (bytes.isEmpty() || bytes.size > maxBytes) return reject(PairingError.INVALID)
        val text = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
                .removePrefix("\uFEFF")
        }.getOrNull() ?: return reject(PairingError.INVALID)
        if (tooDeep(text)) return reject(PairingError.INVALID)
        val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: return reject(PairingError.INVALID)
        if (hasCredential(root) || root.string("format") != "openbot.orbit.pair") return reject(PairingError.INVALID)

        val version = (root["version"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()
            ?: return reject(PairingError.INVALID)
        if (version != 1) return reject(PairingError.UNSUPPORTED_VERSION)
        if ("name" in root && root.string("name") == null) return reject(PairingError.INVALID)
        if ("expiresAt" in root) {
            val stamp = root.string("expiresAt")?.takeIf { it.endsWith("Z") }
            val expiry = stamp?.let { runCatching { Instant.parse(it) }.getOrNull() }
                ?: return reject(PairingError.INVALID)
            if (!expiry.isAfter(now)) return reject(PairingError.EXPIRED)
        }

        val endpoints = root["endpoints"] as? JsonArray ?: return reject(PairingError.INVALID)
        if (endpoints.size !in 1..2) return reject(PairingError.INVALID)
        val urls = LinkedHashMap<String, String>()
        for (element in endpoints) {
            val endpoint = element as? JsonObject ?: return reject(PairingError.INVALID)
            val kind = endpoint.string("kind") ?: return reject(PairingError.INVALID)
            if (kind != "gateway" && kind != "api") return reject(PairingError.UNSUPPORTED_KIND)
            val url = endpoint.string("url") ?: return reject(PairingError.INVALID_URL)
            val schemes = if (kind == "gateway") listOf("ws", "wss") else listOf("http", "https")
            val normalized = normalizeUrl(url, schemes) ?: return reject(PairingError.INVALID_URL)
            if (urls.put(kind, normalized) != null) return reject(PairingError.INVALID)
        }
        val gateway = urls["gateway"] ?: return reject(PairingError.INVALID)
        return PairingResult.Valid(PairingConfig(root.string("name")?.take(60), gateway, urls["api"]))
    }

    /** Blocking DNS lookups: call off the main thread. */
    fun cleartextError(
        config: PairingConfig,
        resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }
    ): PairingError? = listOfNotNull(config.gatewayUrl, config.apiUrl)
        .firstOrNull { CleartextPolicy.errorFor(it, resolve) != null }
        ?.let { PairingError.CLEARTEXT }

    fun httpUrl(url: String): HttpUrl? = url
        .replaceFirst(Regex("^ws://", RegexOption.IGNORE_CASE), "http://")
        .replaceFirst(Regex("^wss://", RegexOption.IGNORE_CASE), "https://")
        .toHttpUrlOrNull()

    fun normalizeUrl(raw: String, schemes: List<String>): String? {
        if (raw.length > 2048 || raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        val scheme = raw.substringBefore("://", "").lowercase()
        if (scheme !in schemes) return null
        val rest = raw.substring(scheme.length + 3)
        val authority = rest.takeWhile { it != '/' && it != '?' && it != '#' }
        if (authority.isEmpty() || '@' in authority || '#' in rest) return null
        val normalized = "$scheme://$rest"
        val parsed = httpUrl(normalized) ?: return null
        if (parsed.queryParameterNames.any { it.lowercase() in CREDENTIAL_NAMES }) return null
        return normalized
    }

    private fun reject(error: PairingError) = PairingResult.Rejected(error)

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun tooDeep(text: String): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in text) {
            when {
                escaped -> escaped = false
                inString -> if (c == '\\') escaped = true else if (c == '"') inString = false
                c == '"' -> inString = true
                c == '{' || c == '[' -> if (++depth > MAX_DEPTH) return true
                c == '}' || c == ']' -> depth--
            }
        }
        return false
    }

    private fun hasCredential(element: JsonElement): Boolean = when (element) {
        is JsonObject -> element.any { (name, value) -> name.lowercase() in CREDENTIAL_NAMES || hasCredential(value) }
        is JsonArray -> element.any(::hasCredential)
        else -> false
    }
}

/** Saving an accepted pairing: the token goes only to [SecretVault], addresses go to settings. */
object PairingStore {
    /** Trimmed token, or null when empty or unsafe in an HTTP header. */
    fun cleanToken(raw: String): String? =
        raw.trim().takeIf { t -> t.length in 1..4096 && t.all { it.code in 0x21..0x7E } }

    /** True when saving would drop API keys that belong to a different, previously set API host. */
    fun replacesApiHost(previousApiUrl: String, config: PairingConfig): Boolean {
        val previous = PairingConfigParser.httpUrl(previousApiUrl.trim())?.host ?: return false
        return previous != config.apiUrl?.let(PairingConfigParser::httpUrl)?.host
    }

    /**
     * Writes the secrets and returns the settings to apply. Keys saved for another API host are
     * removed so an imported config cannot collect them, and the Gateway token is reused for the
     * API only when both are on the same host.
     */
    fun save(config: PairingConfig, token: String, previousApiUrl: String, vault: SecretVault): Map<String, String> {
        if (replacesApiHost(previousApiUrl, config)) {
            listOf(SecretKeys.OPENAI_API_KEY, SecretKeys.STT_API_KEY, SecretKeys.LLM_API_KEY, SecretKeys.TTS_API_KEY)
                .forEach { vault.putSecret(it, null) }
        }
        vault.putSecret(SecretKeys.GATEWAY_TOKEN, token)
        val apiHost = config.apiUrl?.let(PairingConfigParser::httpUrl)?.host
        if (apiHost != null && apiHost == PairingConfigParser.httpUrl(config.gatewayUrl)?.host &&
            !vault.hasSecret(SecretKeys.OPENAI_API_KEY)
        ) {
            vault.putSecret(SecretKeys.OPENAI_API_KEY, token)
        }
        return linkedMapOf(
            HubSettingKeys.PER_STAGE_OVERRIDES_ENABLED to "false",
            HubSettingKeys.GATEWAY_WS_URL to config.gatewayUrl,
            HubSettingKeys.OPENAI_BASE_URL to config.apiUrl.orEmpty(),
            HubSettingKeys.BACKEND_MODE to HubBackendMode.OPENBOT_GATEWAY.id
        )
    }

    /** Removes a token the server refused, including its copy used for the API. */
    fun forget(token: String, vault: SecretVault) {
        listOf(SecretKeys.GATEWAY_TOKEN, SecretKeys.OPENAI_API_KEY)
            .filter { vault.getSecret(it) == token }
            .forEach { vault.putSecret(it, null) }
    }
}

enum class PairingProbeResult { CONNECTED, TOKEN_REJECTED, UNREACHABLE }

/** One real WebSocket upgrade against the Gateway; nothing else counts as connected. */
object PairingProbe {
    suspend fun probe(
        client: OkHttpClient,
        gatewayUrl: String,
        token: String,
        timeoutMs: Long = 8_000L
    ): PairingProbeResult {
        val result = CompletableDeferred<PairingProbeResult>()
        val socket = runCatching {
            val scoped = client.forEndpoint(gatewayUrl).newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .followRedirects(false)
                .build()
            val request = Request.Builder().url(gatewayUrl).header("Authorization", "Bearer $token").build()
            scoped.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    result.complete(PairingProbeResult.CONNECTED)
                    webSocket.close(1000, "pairing_probe")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    result.complete(
                        if (response?.code == 401 || response?.code == 403) PairingProbeResult.TOKEN_REJECTED
                        else PairingProbeResult.UNREACHABLE
                    )
                }
            })
        }.getOrElse { error ->
            if (error !is IllegalArgumentException && error !is IOException) throw error
            return PairingProbeResult.UNREACHABLE
        }
        return withTimeoutOrNull(timeoutMs) { result.await() } ?: PairingProbeResult.UNREACHABLE.also { socket.cancel() }
    }
}
