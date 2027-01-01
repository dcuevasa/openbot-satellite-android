package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.CleartextPolicy
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException

/** Connect-time DNS check: a public or mixed answer fails closed, which stops rebinding. */
class LocalOnlyDns(private val delegate: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = delegate.lookup(hostname)
        if (!CleartextPolicy.allows(addresses)) {
            throw UnknownHostException("$hostname is not LAN or Tailscale only; cleartext is refused.")
        }
        return addresses
    }

    override fun equals(other: Any?) = other is LocalOnlyDns && other.delegate == delegate
    override fun hashCode() = delegate.hashCode()
}

private fun requireLocalLiteral(url: HttpUrl) {
    val literal = CleartextPolicy.literalAddress(url.host) ?: return
    if (!CleartextPolicy.isLocal(literal)) throw IOException("Cleartext to a public address is refused.")
}

/**
 * The client to use for [url]. TLS endpoints may not be redirected down to cleartext. Cleartext
 * endpoints are limited to [CleartextPolicy] hosts on every connection and redirect hop.
 */
fun OkHttpClient.forEndpoint(url: String, dns: Dns = Dns.SYSTEM): OkHttpClient {
    val builder = newBuilder().followSslRedirects(false)
    if (CleartextPolicy.isCleartext(url)) {
        builder
            .dns(LocalOnlyDns(dns))
            .proxy(Proxy.NO_PROXY)
            // IP literals never reach Dns, and WebSockets skip network interceptors.
            .addInterceptor(Interceptor { chain ->
                requireLocalLiteral(chain.request().url)
                chain.proceed(chain.request())
            })
            .addNetworkInterceptor(Interceptor { chain ->
                val peer = chain.connection()?.route()?.socketAddress?.address
                if (peer == null || !CleartextPolicy.isLocal(peer)) {
                    throw IOException("Cleartext to a public address is refused.")
                }
                chain.proceed(chain.request())
            })
        if (url.trim().startsWith("ws://", ignoreCase = true)) builder.followRedirects(false)
    }
    return builder.build()
}

/** Names of the configured endpoints that are unencrypted, for the persistent warning. */
fun HubBackendSettings.cleartextEndpointLabels(): List<String> = buildList {
    if (CleartextPolicy.isCleartext(gatewayWsUrl)) add("Gateway")
    if (CleartextPolicy.isCleartext(openAiBaseUrl)) add("OpenAI")
    if (perStageOverridesEnabled) {
        if (CleartextPolicy.isCleartext(sttBaseUrlOverride)) add("STT")
        if (CleartextPolicy.isCleartext(llmBaseUrlOverride)) add("LLM")
        if (CleartextPolicy.isCleartext(ttsBaseUrlOverride)) add("TTS")
    }
}
