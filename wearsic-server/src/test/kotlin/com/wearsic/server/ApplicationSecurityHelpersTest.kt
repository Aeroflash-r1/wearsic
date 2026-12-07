package com.wearsic.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure helpers behind the server's auth/rate-limit/proxy-trust decisions.
 * These are the parts that were previously untestable inline logic.
 */
class ApplicationSecurityHelpersTest {

    @Test
    fun `bind host is loopback for an open server unless LAN exposure is opted in`() {
        assertEquals("127.0.0.1", resolveBindHost(apiKey = null, explicitHost = null, allowUnauthenticatedLan = false))
        assertEquals("0.0.0.0", resolveBindHost(apiKey = null, explicitHost = null, allowUnauthenticatedLan = true))
        // With a key, LAN/reverse-proxy reachability is the useful default.
        assertEquals("0.0.0.0", resolveBindHost(apiKey = "secret", explicitHost = null, allowUnauthenticatedLan = false))
        // An explicit host always wins.
        assertEquals("127.0.0.1", resolveBindHost(apiKey = "secret", explicitHost = "127.0.0.1", allowUnauthenticatedLan = true))
        assertEquals("::1", resolveBindHost(apiKey = null, explicitHost = "::1", allowUnauthenticatedLan = false))
    }

    @Test
    fun `require-key only refuses an actually open server`() {
        assertTrue(shouldRefuseOpenStartup(apiKey = null, requireKey = true))
        assertFalse(shouldRefuseOpenStartup(apiKey = null, requireKey = false))
        assertFalse(shouldRefuseOpenStartup(apiKey = "secret", requireKey = true))
    }

    @Test
    fun `truthy env spellings are recognized case-insensitively`() {
        listOf("1", "true", "TRUE", "yes", " Yes ", "TrUe").forEach {
            assertTrue(isTruthy(it), "'$it' must be truthy")
        }
        listOf(null, "", "0", "false", "no", "on", "2", "garbage").forEach {
            assertFalse(isTruthy(it), "'$it' must not be truthy")
        }
    }

    @Test
    fun `forwarded headers are ignored without an explicit trust-proxy opt-in`() {
        assertEquals(
            "203.0.113.5",
            peerKeyFrom(
                remoteHost = "203.0.113.5",
                cfConnectingIp = "1.2.3.4",
                forwardedFor = "9.9.9.9",
                trustProxy = false,
            ),
        )
        // Even a loopback peer must not be trusted unless configured.
        assertEquals(
            "127.0.0.1",
            peerKeyFrom("127.0.0.1", "1.2.3.4", "9.9.9.9", trustProxy = false),
        )
    }

    @Test
    fun `forwarded headers are trusted only from a loopback peer when enabled`() {
        assertEquals(
            "1.2.3.4",
            peerKeyFrom("127.0.0.1", "1.2.3.4", "9.9.9.9", trustProxy = true),
        )
        // A remote peer can lie in the headers; its socket address wins.
        assertEquals(
            "203.0.113.5",
            peerKeyFrom("203.0.113.5", "1.2.3.4", "9.9.9.9", trustProxy = true),
        )
        assertEquals(
            "1.2.3.4",
            peerKeyFrom("0:0:0:0:0:0:0:1", "1.2.3.4", null, trustProxy = true),
        )
    }

    @Test
    fun `x-forwarded-for uses the rightmost entry added by the trusted proxy`() {
        // "X-Forwarded-For: 6.6.6.6 (client), 10.0.0.7 (proxy hop), 203.0.113.9"
        // The rightmost value is the one our trusted proxy appended; the
        // leftmost is caller-controlled.
        assertEquals(
            "203.0.113.9",
            peerKeyFrom(
                remoteHost = "127.0.0.1",
                cfConnectingIp = null,
                forwardedFor = "6.6.6.6, 10.0.0.7, 203.0.113.9",
                trustProxy = true,
            ),
        )
        // Empty entries are skipped.
        assertEquals(
            "203.0.113.9",
            peerKeyFrom("::1", null, "6.6.6.6, , 203.0.113.9,  ", trustProxy = true),
        )
    }

    @Test
    fun `empty remote host is bucketed as unknown`() {
        assertEquals("unknown", peerKeyFrom("", null, null, trustProxy = true))
    }

    @Test
    fun `api key extraction accepts both header forms and trims`() {
        assertEquals("secret", providedApiKey("  secret  ", null))
        assertEquals("secret", providedApiKey(null, "Bearer secret"))
        assertEquals("secret", providedApiKey(null, "  bearer   secret  "))
        assertEquals("secret", providedApiKey("secret", "Bearer other"))
        assertNull(providedApiKey("   ", null))
        assertNull(providedApiKey(null, "   "))
        assertNull(providedApiKey(null, null))
    }
}
