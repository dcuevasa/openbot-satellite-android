package ai.openbot.satellite.core.contracts

import java.net.InetAddress

/**
 * Where `ws://` and `http://` are acceptable: hosts whose every address is loopback, RFC1918,
 * link-local, IPv6 ULA or shared/CGNAT & Tailscale. Everything else needs TLS. See docs/ARCHITECTURE.md.
 */
object CleartextPolicy {
    const val WARNING = "Unencrypted (LAN/Tailscale)"

    fun isCleartext(url: String): Boolean {
        val trimmed = url.trim()
        return trimmed.startsWith("ws://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)
    }

    fun isLocal(address: InetAddress): Boolean = isLocal(address.address)

    /** [raw] is 4 or 16 network-order bytes; IPv4-mapped IPv6 is judged as the IPv4 address. */
    fun isLocal(raw: ByteArray): Boolean {
        val b = IntArray(raw.size) { raw[it].toInt() and 0xFF }
        return when (raw.size) {
            4 -> b[0] == 127 || b[0] == 10 ||
                (b[0] == 172 && b[1] in 16..31) ||
                (b[0] == 192 && b[1] == 168) ||
                (b[0] == 169 && b[1] == 254) ||
                (b[0] == 100 && b[1] in 64..127)
            16 -> when {
                (0..9).all { b[it] == 0 } && b[10] == 0xFF && b[11] == 0xFF -> isLocal(raw.copyOfRange(12, 16))
                (0..14).all { b[it] == 0 } && b[15] == 1 -> true // ::1
                b[0] == 0xFE && (b[1] and 0xC0) == 0x80 -> true // fe80::/10
                else -> (b[0] and 0xFE) == 0xFC // fc00::/7, which includes Tailscale's fd7a:115c:a1e0::/48
            }
            else -> false
        }
    }

    /** True only for a non-empty answer with no public address. */
    fun allows(addresses: List<InetAddress>): Boolean = addresses.isNotEmpty() && addresses.all(::isLocal)

    /** The address named by an IP literal host, parsed without DNS; null for a host name. */
    fun literalAddress(host: String): InetAddress? {
        val bare = host.trim().removePrefix("[").removeSuffix("]")
        val literal = ':' in bare || (bare.isNotEmpty() && bare.all { it.isDigit() || it == '.' })
        return if (literal) runCatching { InetAddress.getByName(bare) }.getOrNull() else null
    }

    /**
     * Null when [url] may be used, otherwise the reason. Resolves host names, so call it off
     * the main thread.
     */
    fun errorFor(
        url: String,
        resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }
    ): String? {
        if (!isCleartext(url)) return null
        val host = runCatching { java.net.URI(url.trim()).authority }.getOrNull()
            ?.substringAfterLast('@')
            ?.let { if (it.startsWith("[")) it.substringBefore(']') + "]" else it.substringBefore(':') }
            ?.takeIf { it.isNotBlank() }
            ?: return "Invalid URL"
        val addresses = literalAddress(host)?.let(::listOf)
            ?: runCatching { resolve(host) }.getOrDefault(emptyList())
        return when {
            addresses.isEmpty() -> "Cannot resolve $host; use https:// or wss://"
            allows(addresses) -> null
            else -> "$host is not a LAN or Tailscale address; use https:// or wss://"
        }
    }
}
