package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.CleartextPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Why a setup code, file or field was refused; [message] is the user-facing copy. */
enum class PairingError(val message: String) {
    INVALID("This isn't a valid Reboot Assistant setup code. Scan another code or import a config file."),
    UNSUPPORTED_VERSION("This setup code uses an unsupported version. Ask for a version 1 Reboot Assistant config."),
    EXPIRED("This setup code has expired. Ask for a current code or config."),
    CLEARTEXT(
        "This unencrypted address isn't on a permitted local network. Use HTTPS/WSS or a loopback, " +
            "private-LAN, link-local, ULA, or Tailscale address."
    ),
    INVALID_URL("Enter a valid absolute Gateway/API URL using the supported protocol."),
    INVALID_TOKEN("Enter a bearer token without spaces or line breaks."),
    UNSUPPORTED_KIND("This config includes an endpoint type not supported yet. Use a Gateway and optional API endpoint.")
}

data class PairingConfig(
    val name: String?,
    val gatewayUrl: String,
    val apiUrl: String?,
    /** Claimed by the unsigned source: freshness only, not replay protection. */
    val expiresAt: Instant? = null
) {
    val cleartext: Boolean
        get() = CleartextPolicy.isCleartext(gatewayUrl) || apiUrl?.let(CleartextPolicy::isCleartext) == true

    fun isExpired(now: Instant = Instant.now()): Boolean = expiresAt?.let { !it.isAfter(now) } == true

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
    private const val MAX_NAME = 128
    private const val MAX_URL = 2048
    private val ROOT_FIELDS = setOf("format", "version", "name", "expiresAt", "endpoints")
    private val ENDPOINT_FIELDS = setOf("kind", "url")
    private val CREDENTIAL_NAMES = setOf(
        "token", "bearertoken", "authorization", "accesstoken", "access_token", "apikey", "api_key",
        "password", "secret", "key"
    )

    /** Reads at most one byte past [maxBytes], whatever length the source claims. */
    fun readCapped(input: InputStream, maxBytes: Int = MAX_FILE_BYTES): ByteArray {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (out.size() <= maxBytes) {
            val n = input.read(chunk, 0, minOf(chunk.size, maxBytes + 1 - out.size()))
            if (n < 0) break
            out.write(chunk, 0, n)
        }
        return out.toByteArray()
    }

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
        if (hasDuplicateKeys(text) || hasCredential(root) || root.string("format") != "reboot.assistant.pair") {
            return reject(PairingError.INVALID)
        }

        val version = (root["version"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()
            ?: return reject(PairingError.INVALID)
        if (version != 1) return reject(PairingError.UNSUPPORTED_VERSION)
        if (!ROOT_FIELDS.containsAll(root.keys)) return reject(PairingError.INVALID)
        val name = root.string("name")
        if ("name" in root && (name == null || name.length > MAX_NAME || name.any(::isHiddenCharacter))) {
            return reject(PairingError.INVALID)
        }
        var expiresAt: Instant? = null
        if ("expiresAt" in root) {
            val stamp = root.string("expiresAt")?.takeIf { it.endsWith("Z") }
            val expiry = stamp?.let { runCatching { Instant.parse(it) }.getOrNull() }
                ?: return reject(PairingError.INVALID)
            if (!expiry.isAfter(now)) return reject(PairingError.EXPIRED)
            expiresAt = expiry
        }

        val endpoints = root["endpoints"] as? JsonArray ?: return reject(PairingError.INVALID)
        if (endpoints.size !in 1..2) return reject(PairingError.INVALID)
        val urls = LinkedHashMap<String, String>()
        for (element in endpoints) {
            val endpoint = element as? JsonObject ?: return reject(PairingError.INVALID)
            val kind = endpoint.string("kind") ?: return reject(PairingError.INVALID)
            if (kind != "gateway" && kind != "api") return reject(PairingError.UNSUPPORTED_KIND)
            if (!ENDPOINT_FIELDS.containsAll(endpoint.keys)) return reject(PairingError.INVALID)
            val url = endpoint.string("url") ?: return reject(PairingError.INVALID_URL)
            val schemes = if (kind == "gateway") listOf("ws", "wss") else listOf("http", "https")
            val normalized = normalizeUrl(url, schemes) ?: return reject(PairingError.INVALID_URL)
            if (urls.put(kind, normalized) != null) return reject(PairingError.INVALID)
        }
        val gateway = urls["gateway"] ?: return reject(PairingError.INVALID)
        return PairingResult.Valid(PairingConfig(name, gateway, urls["api"], expiresAt))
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

    /**
     * The one URL rule for imported and typed endpoints. Returns the canonical stored form
     * (lower-case ASCII or punycode host, default port removed) or null. Neither endpoint
     * contract uses a query string, so none is accepted.
     */
    fun normalizeUrl(raw: String, schemes: List<String>): String? {
        if (raw.length > MAX_URL || raw.any { it.isWhitespace() || isHiddenCharacter(it) || it == '\\' }) return null
        val scheme = raw.substringBefore("://", "").lowercase()
        if (scheme !in schemes) return null
        val rest = raw.substring(scheme.length + 3)
        val authority = rest.takeWhile { it != '/' && it != '?' && it != '#' }
        if (authority.isEmpty() || '@' in authority || '#' in rest || '?' in rest) return null
        val parsed = httpUrl("$scheme://$rest") ?: return null
        return "$scheme://" + parsed.toString().substringAfter("://")
    }

    /** scheme://host[:port] of a valid URL, for display and same-origin checks. */
    fun origin(url: String): String? {
        val parsed = httpUrl(url.trim()) ?: return null
        val host = if (':' in parsed.host) "[${parsed.host}]" else parsed.host
        val port = if (parsed.port == HttpUrl.defaultPort(parsed.scheme)) "" else ":${parsed.port}"
        return url.trim().substringBefore("://").lowercase() + "://" + host + port
    }

    private fun isHiddenCharacter(c: Char) = c.isISOControl() || c.category == CharCategory.FORMAT ||
        c.category == CharCategory.LINE_SEPARATOR || c.category == CharCategory.PARAGRAPH_SEPARATOR

    /** The JSON library keeps the last of two equal keys, so look for repeats in the source text. */
    private fun hasDuplicateKeys(text: String): Boolean {
        val scopes = ArrayList<HashSet<String>?>()
        var i = 0
        while (i < text.length) {
            when (text[i]) {
                '{' -> scopes.add(HashSet())
                '[' -> scopes.add(null)
                '}', ']' -> scopes.removeLastOrNull()
                '"' -> {
                    var end = i + 1
                    while (end < text.length && text[end] != '"') end += if (text[end] == '\\') 2 else 1
                    var next = end + 1
                    while (next < text.length && text[next].isWhitespace()) next++
                    val keys = scopes.lastOrNull()
                    if (next < text.length && text[next] == ':' && keys != null) {
                        val key = runCatching {
                            (Json.parseToJsonElement(text.substring(i, end + 1)) as JsonPrimitive).content
                        }.getOrNull()
                        if (key == null || !keys.add(key)) return true
                    }
                    i = end
                }
            }
            i++
        }
        return false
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
    private val gatewayCredentialSlots = listOf(
        SecretKeys.GATEWAY_TOKEN,
        SecretKeys.OPENAI_API_KEY,
        SecretKeys.STT_API_KEY,
        SecretKeys.LLM_API_KEY,
        SecretKeys.TTS_API_KEY
    )
    private val apiCredentialSlots = listOf(
        SecretKeys.OPENAI_API_KEY,
        SecretKeys.STT_API_KEY,
        SecretKeys.LLM_API_KEY,
        SecretKeys.TTS_API_KEY
    )

    /** Trimmed token, or null when empty or unsafe in an HTTP header. */
    fun cleanToken(raw: String): String? =
        raw.trim().takeIf { t -> t.length in 1..4096 && t.all { it.code in 0x21..0x7E } }

    /** True when saving would drop API keys that belong to a different, previously set API origin. */
    fun replacesApiOrigin(previousApiUrl: String, config: PairingConfig): Boolean {
        return endpointOriginChanged(previousApiUrl, config.apiUrl.orEmpty())
    }

    fun endpointOriginChanged(previousUrl: String, nextUrl: String): Boolean =
        previousUrl.originForComparison() != nextUrl.originForComparison()

    /**
     * Second phase of pairing, after the probe. The candidate token is stored only if the Gateway
     * accepted it. Returns the settings to apply, or null when the token was refused.
     * A stored token or key never follows an endpoint to a different origin.
     */
    fun commit(
        config: PairingConfig,
        result: PairingProbeResult,
        token: String,
        previousApiUrl: String,
        vault: SecretVault,
        clock: () -> Instant = { Instant.now() }
    ): Map<String, String>? {
        if (result != PairingProbeResult.CONNECTED || config.isExpired(clock())) return null
        val acceptedToken = cleanToken(token) ?: return null

        synchronized(vault) {
            val previousToken = vault.getSecret(SecretKeys.GATEWAY_TOKEN)
            val replaceApiKeys = replacesApiOrigin(previousApiUrl, config)
            val secretsToCommit = linkedMapOf<String, String?>()
            gatewayCredentialSlots.forEach { slot ->
                val saved = vault.getSecret(slot)
                if (slot == SecretKeys.GATEWAY_TOKEN || replaceApiKeys || saved == acceptedToken ||
                    (previousToken != null && saved == previousToken)
                ) {
                    secretsToCommit[slot] = null
                }
            }
            if (config.isExpired(clock())) return null
            secretsToCommit[SecretKeys.GATEWAY_TOKEN] = acceptedToken
            vault.putSecrets(secretsToCommit)
        }
        return linkedMapOf(
            HubSettingKeys.PER_STAGE_OVERRIDES_ENABLED to "false",
            HubSettingKeys.GATEWAY_WS_URL to config.gatewayUrl,
            HubSettingKeys.OPENAI_BASE_URL to config.apiUrl.orEmpty(),
            HubSettingKeys.BACKEND_MODE to HubBackendMode.OPENBOT_GATEWAY.id
        )
    }

    /** Drop API credentials before an edited URL can route them to a new origin. */
    fun forgetApiCredentialsForEndpoint(endpointKey: String, vault: SecretVault) {
        forgetSlots(apiCredentialSlotsForEndpoint(endpointKey), vault)
    }

    /** Clear credentials as part of accepting any API/stage origin change. */
    fun clearApiCredentialsForOriginChange(
        endpointKey: String,
        previousUrl: String,
        nextUrl: String,
        vault: SecretVault
    ): Boolean {
        val slots = apiCredentialSlotsForEndpoint(endpointKey)
        if (slots.isEmpty() || !endpointOriginChanged(previousUrl, nextUrl)) return false
        forgetSlots(slots, vault)
        return true
    }

    /** Removes the token from every Gateway or legacy API-key slot that contains it. */
    fun forget(token: String, vault: SecretVault) {
        if (token.isBlank()) return
        synchronized(vault) {
            forgetSlots(gatewayCredentialSlots.filter { vault.getSecret(it) == token }, vault)
        }
    }

    /** A rejection can invalidate a stored token only for the same Gateway origin. */
    fun forgetRejectedGatewayToken(
        token: String,
        candidateGatewayUrl: String,
        previousGatewayUrl: String?,
        vault: SecretVault
    ) {
        val candidateOrigin = PairingConfigParser.origin(candidateGatewayUrl) ?: return
        val previousOrigin = previousGatewayUrl?.let(PairingConfigParser::origin) ?: return
        if (candidateOrigin != previousOrigin) return
        synchronized(vault) {
            if (vault.getSecret(SecretKeys.GATEWAY_TOKEN) == token) {
                forgetGatewayCredentials(vault)
            }
        }
    }

    /** Captures the old Gateway token before clearing it and any legacy API-key copies. */
    fun forgetGatewayCredentials(vault: SecretVault) {
        synchronized(vault) {
            vault.getSecret(SecretKeys.GATEWAY_TOKEN)?.let { forget(it, vault) }
        }
    }

    private fun forgetSlots(slots: List<String>, vault: SecretVault) {
        synchronized(vault) {
            val removals: Map<String, String?> = slots
                .filter { vault.getSecret(it) != null }
                .associateWith { null }
            if (removals.isNotEmpty()) vault.putSecrets(removals)
        }
    }

    private fun apiCredentialSlotsForEndpoint(endpointKey: String): List<String> = when (endpointKey) {
        HubSettingKeys.OPENAI_BASE_URL -> apiCredentialSlots
        HubSettingKeys.STT_BASE_URL_OVERRIDE -> listOf(SecretKeys.OPENAI_API_KEY, SecretKeys.STT_API_KEY)
        HubSettingKeys.LLM_BASE_URL_OVERRIDE -> listOf(SecretKeys.OPENAI_API_KEY, SecretKeys.LLM_API_KEY)
        HubSettingKeys.TTS_BASE_URL_OVERRIDE -> listOf(SecretKeys.OPENAI_API_KEY, SecretKeys.TTS_API_KEY)
        else -> emptyList()
    }

    private fun String.originForComparison(): String? =
        if (isBlank()) null else PairingConfigParser.origin(this) ?: this
}

enum class PairingProbeResult { CONNECTED, TOKEN_REJECTED, UNREACHABLE }

/** One real round trip: upgrade with the token, send `hello`, and require `auth.ok`. */
object PairingProbe {
    /** Recheck unsigned freshness immediately before starting the network probe. */
    suspend fun probe(
        client: OkHttpClient,
        config: PairingConfig,
        token: String,
        timeoutMs: Long = 8_000L,
        clock: () -> Instant = { Instant.now() }
    ): PairingProbeResult? {
        if (config.isExpired(clock())) return null
        return probe(client, config.gatewayUrl, token, timeoutMs)
    }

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
                    webSocket.send(
                        GatewayEnvelopeCodec.encode(
                            type = "hello",
                            deviceId = HubBackendSettings.DEFAULT_DEVICE_ID,
                            seq = 1L,
                            payload = buildJsonObject {
                                put("room", "ASSISTANT")
                                put("last_seq", 0L)
                                put("client", "openbot-satellite-android")
                            }
                        )
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    when (GatewayEnvelopeCodec.decode(text)?.type) {
                        "auth.ok" -> result.complete(PairingProbeResult.CONNECTED)
                        "auth.error" -> result.complete(PairingProbeResult.TOKEN_REJECTED)
                        else -> return
                    }
                    webSocket.close(1000, "pairing_probe")
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    result.complete(
                        if (code == 4001 || code == 4003) PairingProbeResult.TOKEN_REJECTED
                        else PairingProbeResult.UNREACHABLE
                    )
                    webSocket.close(1000, null)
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
        return try {
            withTimeoutOrNull(timeoutMs) { result.await() } ?: PairingProbeResult.UNREACHABLE
        } finally {
            // Also runs when the caller is cancelled; harmless after a clean close has started.
            if (!result.isCompleted) socket.cancel()
        }
    }
}
