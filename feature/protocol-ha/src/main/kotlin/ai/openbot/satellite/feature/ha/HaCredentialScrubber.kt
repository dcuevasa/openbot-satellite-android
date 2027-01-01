package ai.openbot.satellite.feature.ha

/**
 * Pure-Kotlin credential masking and log/diagnostic scrubber for Home Assistant
 * long-lived access tokens and ESPHome Noise `NNpsk0` pre-shared keys.
 */
object HaCredentialScrubber {
    private val BEARER_REGEX = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/\-=]+""")
    private val HEADER_REGEX = Regex("""(?i)\b(authorization|x-api-key|api-key)\s*[:=]\s*([^\s,;]+)""")
    private val QUERY_REGEX = Regex("""(?i)([?&](?:access_token|token|noise_psk|psk|api_key|apikey|key)=)([^&\s]+)""")
    private val JSON_REGEX = Regex(
        """(?i)("(?:access_token|token|noise_psk|psk|api_key|apiKey|authorization|secret|password)"\s*:\s*")([^"]*)(")"""
    )

    fun maskSecret(secret: String?): String {
        val value = secret?.trim().orEmpty()
        if (value.isEmpty()) return ""
        return if (value.length < 10) {
            "••••••••"
        } else {
            "••••••••" + value.takeLast(4)
        }
    }

    fun redact(text: String?, knownSecrets: Collection<String> = emptyList()): String {
        if (text.isNullOrEmpty()) return ""
        var out: String = text
        for (secret in knownSecrets) {
            val trimmed = secret.trim()
            if (trimmed.length >= 4) {
                out = out.replace(trimmed, "[REDACTED]")
            }
        }
        out = BEARER_REGEX.replace(out, "Bearer [REDACTED]")
        out = HEADER_REGEX.replace(out) { m -> "${m.groupValues[1]}: [REDACTED]" }
        out = QUERY_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        out = JSON_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }
        return out
    }
}
