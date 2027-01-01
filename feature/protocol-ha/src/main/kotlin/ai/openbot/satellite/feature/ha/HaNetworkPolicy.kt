package ai.openbot.satellite.feature.ha

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** Where unencrypted or unauthenticated traffic may travel: this device or a Tailscale tunnel. */
object HaNetworkPolicy {
    private val VPN_INTERFACE_PREFIXES = listOf("tun", "tailscale", "wg")

    fun isTailscaleRange(address: InetAddress): Boolean {
        val b = address.address
        return when (b.size) {
            4 -> b[0].toInt() == 100 && (b[1].toInt() and 0xC0) == 0x40
            16 -> b.copyOf(6).contentEquals(
                byteArrayOf(0xFD.toByte(), 0x7A, 0x11, 0x5C, 0xA1.toByte(), 0xE0.toByte())
            )
            else -> false
        }
    }

    /** This device's tunnel address, or null when no VPN is up. Carrier CGNAT interfaces are ignored. */
    fun vpnAddress(): InetAddress? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { nic -> nic.isUp && VPN_INTERFACE_PREFIXES.any { nic.name.startsWith(it) } }
            .flatMap { it.inetAddresses.toList() }
            .filter(::isTailscaleRange)
            .minByOrNull { it.address.size }
    }.getOrNull()

    fun isTrustedPath(address: InetAddress): Boolean =
        address.isLoopbackAddress || (isTailscaleRange(address) && vpnAddress() != null)

    /** Resolves only to trusted-path addresses, so DNS cannot redirect cleartext elsewhere. */
    val trustedDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            Dns.SYSTEM.lookup(hostname).filter(::isTrustedPath)
                .ifEmpty { throw UnknownHostException("Not a loopback or VPN address.") }
    }

    /** Null when the access token may be sent to [wsUrl], otherwise the reason it may not. */
    fun tokenTransportError(wsUrl: String, allowInsecureLocal: Boolean): String? {
        if (wsUrl.startsWith("wss://", ignoreCase = true)) return null
        if (!allowInsecureLocal) return "HA needs https:// (wss); the token is not sent in cleartext"
        val host = wsUrl.toHttpUrlOrNull()?.host
            ?: ("http://" + wsUrl.substringAfter("://")).toHttpUrlOrNull()?.host
            ?: return "Invalid HA URL"
        return runCatching { trustedDns.lookup(host) }.fold(
            onSuccess = { null },
            onFailure = { "Insecure HA is limited to loopback or VPN addresses" }
        )
    }
}

/**
 * Downloads reply and announcement audio named by a remote peer. Only the configured Home
 * Assistant origin is fetched, without redirects, and only a bounded WAV body is returned.
 */
class HaMediaFetcher(
    private val baseClient: OkHttpClient,
    private val maxBytes: Int = 8 * 1024 * 1024
) {
    fun fetch(url: String, haUrl: String, allowInsecureLocal: Boolean): ByteArray? = runCatching {
        val origin = originOf(haUrl) ?: return null
        val target = origin.resolve(url) ?: return null
        if (target.scheme != origin.scheme || target.host != origin.host || target.port != origin.port) return null
        val builder = baseClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS)
        if (!target.isHttps) {
            if (!allowInsecureLocal) return null
            // IP literals skip DNS in some clients, so check the host here as well.
            HaNetworkPolicy.trustedDns.lookup(target.host)
            builder.dns(HaNetworkPolicy.trustedDns)
        }
        builder.build().newCall(okhttp3.Request.Builder().url(target).build()).execute().use { response ->
            val body = response.body ?: return null
            if (!response.isSuccessful || body.contentType()?.type != "audio") return null
            if (body.contentLength() > maxBytes) return null
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            val stream = body.byteStream()
            while (true) {
                val n = stream.read(chunk)
                if (n < 0) break
                if (out.size() + n > maxBytes) return null
                out.write(chunk, 0, n)
            }
            out.toByteArray().takeIf(::isWav)
        }
    }.getOrNull()

    private fun originOf(haUrl: String): HttpUrl? {
        val ws = HaWebSocketClient.normalizeWebSocketUrl(haUrl) ?: return null
        val scheme = if (ws.startsWith("wss://", ignoreCase = true)) "https" else "http"
        return "$scheme://${ws.substringAfter("://")}".toHttpUrlOrNull()
    }

    private fun isWav(bytes: ByteArray): Boolean =
        bytes.size >= 44 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE"
}
