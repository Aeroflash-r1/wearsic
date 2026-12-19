package com.wearsic.app

import com.wearsic.app.data.PairingPayloads
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins the phone -> watch pairing wire contract. Regression: a server with
 * no API key (a supported LAN setup) was rejected by the watch receiver
 * because a blank key failed the key-length rule, while the phone reported
 * the push as sent — pairing silently did nothing.
 */
class PairingPayloadsTest {

    private fun legacy(text: String) = PairingPayloads.parseLegacy(text.toByteArray(Charsets.UTF_8))

    @Test
    fun urlAndKey_areAccepted() {
        val parsed = legacy("http://192.168.1.50:8080\nsecret-key-123")
        assertNotNull(parsed)
        assertEquals("http://192.168.1.50:8080", parsed!!.url)
        assertEquals("secret-key-123", parsed.apiKey)
    }

    @Test
    fun keylessLanServer_isAccepted() {
        val parsed = legacy("http://192.168.1.50:8080\n")
        assertNotNull(parsed)
        assertEquals("http://192.168.1.50:8080", parsed!!.url)
        assertEquals("", parsed.apiKey)
        // No second line at all is the same keyless server.
        val single = legacy("http://192.168.1.50:8080")
        assertNotNull(single)
        assertEquals("", single!!.apiKey)
    }

    @Test
    fun tooShortKey_isRejected() {
        assertNull(legacy("http://192.168.1.50:8080\nshort"))
    }

    @Test
    fun invalidUrl_isRejected() {
        assertNull(legacy("not a url\nsecret-key-123"))
        // Cleartext to a public host is refused by the shared URL policy.
        assertNull(legacy("http://example.com\nsecret-key-123"))
        // https to a public host is fine.
        assertNotNull(legacy("https://music.example.com\nsecret-key-123"))
    }

    @Test
    fun profileEntry_allowsBlankKeyAndTrimsKey() {
        assertEquals(
            "http://192.168.1.50:8080" to "",
            PairingPayloads.validateProfile("http://192.168.1.50:8080", ""),
        )
        assertEquals(
            "https://music.example.com" to "secret-key-123",
            PairingPayloads.validateProfile("https://music.example.com", "  secret-key-123  "),
        )
        assertNull(PairingPayloads.validateProfile("ftp://x", "secret-key-123"))
        assertNull(PairingPayloads.validateProfile("http://192.168.1.50:8080", "bad"))
    }
}
