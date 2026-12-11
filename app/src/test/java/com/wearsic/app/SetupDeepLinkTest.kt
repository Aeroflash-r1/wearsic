package com.wearsic.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SetupDeepLinkTest {

    @Test
    fun `parses url and key from a pairing link`() {
        val parsed = parseSetupDeepLink(
            "wearsic://setup?url=http%3A%2F%2F192.168.1.41%3A8080&key=abc12345"
        )
        assertEquals("http://192.168.1.41:8080" to "abc12345", parsed)
    }

    @Test
    fun `parses unencoded values too`() {
        val parsed = parseSetupDeepLink("wearsic://setup?url=http://10.0.0.2:8080&key=sekret99")
        assertEquals("http://10.0.0.2:8080" to "sekret99", parsed)
    }

    @Test
    fun `rejects anything that is not a complete pairing link`() {
        assertNull(parseSetupDeepLink(null))
        assertNull(parseSetupDeepLink(""))
        assertNull(parseSetupDeepLink("https://example.com/?url=http://x&key=y"))
        assertNull(parseSetupDeepLink("wearsic://setup?url=http://x:8080")) // no key
        assertNull(parseSetupDeepLink("wearsic://setup?key=abc12345")) // no url
        assertNull(parseSetupDeepLink("wearsic://setup?url=ftp://x&key=abc12345"))
        assertNull(parseSetupDeepLink("wearsic://other?url=http://x&key=abc12345"))
    }
}
