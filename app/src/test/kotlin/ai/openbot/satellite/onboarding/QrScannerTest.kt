package ai.openbot.satellite.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QrScannerTest {
    @Test
    fun rejectsMalformedUtf8FromRawQrByteSegments() {
        assertNull(decodeQrPayload("\uFFFD(", listOf(byteArrayOf(0xC3.toByte(), 0x28))))
    }

    @Test
    fun acceptsStrictUtf8AndAsciiQrPayloads() {
        val text = """{"format":"reboot.assistant.pair"}"""
        assertEquals(text, decodeQrPayload(text, listOf(text.toByteArray(Charsets.UTF_8))))
        assertEquals(text, decodeQrPayload(text, null))
        assertNull(decodeQrPayload("é", null))
    }
}
