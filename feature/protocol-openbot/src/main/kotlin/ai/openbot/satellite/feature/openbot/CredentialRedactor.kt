package ai.openbot.satellite.feature.openbot

/**
 * Pure-Kotlin credential masking and log/error scrubbing helper.
 * Ensures bearer tokens, API keys, and auth headers never appear in UI previews or logs.
 */
object CredentialRedactor {
    private val BEARER_REGEX = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/\-=]+""")
    private val HEADER_KEY_REGEX = Regex("""(?i)\b(x-api-key|api-key|authorization)\s*[:=]\s*([^\s,;]+)""")
    private val QUERY_SECRET_REGEX = Regex("""(?i)([?&](?:token|api_key|apikey|access_token|noise_psk|psk|key)=)([^&\s]+)""")
    private val JSON_SECRET_REGEX = Regex(
        """(?i)("(?:token|api_key|apiKey|authorization|access_token|noise_psk|psk|secret|password)"\s*:\s*")([^"]*)(")"""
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
        out = HEADER_KEY_REGEX.replace(out) { m -> "${m.groupValues[1]}: [REDACTED]" }
        out = QUERY_SECRET_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        out = JSON_SECRET_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }
        return out
    }
}
