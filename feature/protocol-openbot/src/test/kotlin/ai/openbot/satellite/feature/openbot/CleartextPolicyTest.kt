package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.CleartextPolicy
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.net.InetAddress

class CleartextPolicyTest {
    private fun address(literal: String) = InetAddress.getByName(literal)

    @Test
    fun rangeBoundaries() {
        val allowed = listOf(
            "127.0.0.0", "127.255.255.255", "::1", "10.0.0.0", "10.255.255.255",
            "172.16.0.0", "172.31.255.255", "192.168.0.0", "192.168.255.255",
            "169.254.0.0", "169.254.255.255", "100.64.0.0", "100.127.255.255",
            "fe80::1", "febf::1", "fc00::1", "fdff::1", "fd7a:115c:a1e0::1", "::ffff:192.168.1.1"
        )
        val denied = listOf(
            "126.255.255.255", "128.0.0.0", "9.255.255.255", "11.0.0.0", "172.15.255.255", "172.32.0.0",
            "192.167.255.255", "192.169.0.0", "169.253.255.255", "169.255.0.0", "100.63.255.255",
            "100.128.0.0", "8.8.8.8", "0.0.0.0", "2001:4860:4860::8888", "fec0::1", "fbff::1", "::", "::2",
            "::ffff:8.8.8.8"
        )
        allowed.forEach { assertEquals(it, true, CleartextPolicy.isLocal(address(it))) }
        denied.forEach { assertEquals(it, false, CleartextPolicy.isLocal(address(it))) }
        // The mapped form must be unwrapped even when it arrives as 16 raw bytes.
        val mapped = ByteArray(16).also { it[10] = -1; it[11] = -1; byteArrayOf(8, 8, 8, 8).copyInto(it, 12) }
        assertEquals(false, CleartextPolicy.isLocal(mapped))
    }

    @Test
    fun saveTimeErrors() {
        val mixed = { _: String -> listOf(address("192.168.1.2"), address("8.8.8.8")) }
        assertNull(CleartextPolicy.errorFor("https://api.openai.com/v1", mixed))
        assertNull(CleartextPolicy.errorFor("wss://8.8.8.8/ws", mixed))
        assertNull(CleartextPolicy.errorFor("http://192.168.1.2:11434/v1", mixed))
        assertNull(CleartextPolicy.errorFor("ws://[fd7a:115c:a1e0::1]:8765/ws", mixed))
        assertNotNull(CleartextPolicy.errorFor("http://8.8.8.8/v1", mixed))
        assertNotNull(CleartextPolicy.errorFor("http://[2001:4860:4860::8888]/v1", mixed))
        assertNotNull(CleartextPolicy.errorFor("ws://box.local/ws", mixed))
        assertNotNull(CleartextPolicy.errorFor("ws://box.local/ws") { emptyList() })
    }

    @Test
    fun dnsFailsClosedOnMixedAnswers() {
        val answers = listOf(address("10.0.0.2"), address("1.1.1.1"))
        val dns = LocalOnlyDns(object : Dns {
            override fun lookup(hostname: String) = answers
        })
        assertThrows(IOException::class.java) { dns.lookup("rebind.example") }
    }

    private fun get(client: OkHttpClient, url: String) =
        client.forEndpoint(url).newCall(Request.Builder().url(url).build()).execute()

    @Test
    fun publicLiteralIsRefusedBeforeAnythingIsSent() {
        val error = assertThrows(IOException::class.java) { get(OkHttpClient(), "http://192.0.2.1/v1") }
        assertEquals("Cleartext to a public address is refused.", error.message)
    }

    @Test
    fun loopbackCleartextWorksAndCannotRedirectToPublic() {
        MockWebServer().use { server ->
            server.start()
            val url = "http://127.0.0.1:${server.port}/a"
            server.enqueue(MockResponse().setBody("ok"))
            get(OkHttpClient(), url).use { assertEquals("ok", it.body!!.string()) }
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://192.0.2.1/b"))
            assertThrows(IOException::class.java) { get(OkHttpClient(), url) }
        }
    }

    @Test
    fun httpsIsAllowedButNotRedirectedDownToCleartext() {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val client = OkHttpClient.Builder()
            .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
            .build()
        MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory(), false)
            server.start()
            val url = "https://localhost:${server.port}/a"
            server.enqueue(MockResponse().setBody("secure"))
            get(client, url).use { assertEquals("secure", it.body!!.string()) }
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://localhost:1/b"))
            get(client, url).use { assertEquals(302, it.code) }
        }
        assertNull(CleartextPolicy.errorFor("https://example.com/v1") { error("TLS needs no lookup") })
    }

    @Test
    fun warningLabelsNameCleartextEndpoints() {
        val settings = HubBackendSettings(gatewayWsUrl = "ws://10.0.0.2/ws", openAiBaseUrl = "https://a.example/v1")
        assertEquals(listOf("Gateway"), settings.cleartextEndpointLabels())
    }
}
