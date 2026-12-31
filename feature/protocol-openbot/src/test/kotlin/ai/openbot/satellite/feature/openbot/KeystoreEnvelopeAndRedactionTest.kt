package ai.openbot.satellite.feature.openbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator

class KeystoreEnvelopeAndRedactionTest {

    @Test
    fun aesGcmEnvelopeRoundTripsWithUniqueIvAndRejectsTampering() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val codec = AesGcmEnvelopeCodec(keyProvider = { key })

        val secret = "orbit-device-token-abcdef123456"
        val enc1 = codec.encrypt(secret)
        val enc2 = codec.encrypt(secret)
        assertNotEquals(enc1, enc2)
        assertFalse(enc1.contains(secret))
        assertEquals(secret, codec.decrypt(enc1))
        assertEquals(secret, codec.decrypt(enc2))

        val tampered = enc1.dropLast(2) + if (enc1.endsWith("AA")) "BB" else "AA"
        var threw = false
        try {
            codec.decrypt(tampered)
        } catch (_: AEADBadTagException) {
            threw = true
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected tamper detection exception", threw)
    }

    @Test
    fun credentialRedactorMasksAndScrubsTokens() {
        assertEquals("", CredentialRedactor.maskSecret(null))
        assertEquals("", CredentialRedactor.maskSecret("   "))
        assertEquals("••••••••", CredentialRedactor.maskSecret("short1"))
        assertEquals("••••••••6789", CredentialRedactor.maskSecret("sk-abcdef123456789"))

        val raw = "Failed Authorization: Bearer mySecretJwt.123 with ?token=abc999 and {\"api_key\":\"sk-live-98765\"}"
        val scrubbed = CredentialRedactor.redact(raw, listOf("sk-live-98765"))
        assertFalse(scrubbed.contains("mySecretJwt.123"))
        assertFalse(scrubbed.contains("abc999"))
        assertFalse(scrubbed.contains("sk-live-98765"))
        assertTrue(scrubbed.contains("[REDACTED]"))
    }

    @Test
    fun hubBackendSettingsToStringDoesNotExposeRawUrls() {
        val settings = HubBackendSettings(
            backendMode = HubBackendMode.OPENBOT_GATEWAY,
            gatewayWsUrl = "wss://private-host.ts.net/ws?token=leak",
            openAiBaseUrl = "https://private-api.example.com/v1"
        )
        val dump = settings.toString()
        assertFalse(dump.contains("leak"))
        assertFalse(dump.contains("private-host"))
        assertTrue(dump.contains("gatewayConfigured=true"))
    }
}
