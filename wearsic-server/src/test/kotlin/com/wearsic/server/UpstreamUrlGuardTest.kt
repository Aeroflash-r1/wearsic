package com.wearsic.server

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * SSRF guard for the audio proxy: only public https upstreams may be opened.
 * A resolver is injected so no test ever touches DNS.
 */
class UpstreamUrlGuardTest {

    private fun guard(vararg addresses: String): UpstreamUrlGuard {
        val resolved = addresses.map { InetAddress.getByName(it) }.toTypedArray()
        return UpstreamUrlGuard(resolve = { resolved })
    }

    @Test
    fun `public https upstream is allowed`() {
        assertTrue(guard("142.250.1.1").isAllowed("https://rr1.googlevideo.com/videoplayback?id=1"))
    }

    @Test
    fun `loopback is blocked even over https`() {
        assertFalse(guard("127.0.0.1").isAllowed("https://localhost/audio"))
        assertFalse(guard("::1").isAllowed("https://[::1]/audio"))
    }

    @Test
    fun `rfc1918 and link-local addresses are blocked`() {
        for (address in listOf("10.1.2.3", "172.16.0.5", "172.31.255.254", "192.168.1.10", "169.254.169.254")) {
            assertFalse(
                guard(address).isAllowed("https://$address/latest/meta-data"),
                "$address must be blocked",
            )
        }
    }

    @Test
    fun `cgnat and tailscale shared space is blocked`() {
        // 100.64.0.0/10 is not internet-routable, but a Tailscale-hosted
        // server can reach other tailnet devices through it.
        for (address in listOf("100.64.0.1", "100.127.255.254")) {
            assertFalse(
                guard(address).isAllowed("https://$address/audio"),
                "$address must be blocked",
            )
        }
    }

    @Test
    fun `decision cache is bounded on a long-lived server`() {
        val g = guard("142.250.1.1")
        for (i in 0 until 2000) {
            g.isAllowed("https://rotating-$i.googlevideo.com/audio")
        }
        assertTrue(
            g.cachedHostCount() <= UpstreamUrlGuard.MAX_DECISIONS,
            "cache grew to ${g.cachedHostCount()} (cap ${UpstreamUrlGuard.MAX_DECISIONS})",
        )
    }

    @Test
    fun `ipv6 unique-local is blocked`() {
        assertFalse(guard("fd00::1").isAllowed("https://[fd00::1]/audio"))
        assertFalse(guard("fc00::1").isAllowed("https://[fc00::1]/audio"))
    }

    @Test
    fun `plain http is rejected for a public host`() {
        assertFalse(guard("142.250.1.1").isAllowed("http://rr1.googlevideo.com/audio"))
    }

    @Test
    fun `non-http schemes and unparseable urls are rejected`() {
        assertFalse(guard("142.250.1.1").isAllowed("file:///etc/passwd"))
        assertFalse(guard("142.250.1.1").isAllowed("ftp://example.com/x"))
        assertFalse(guard("142.250.1.1").isAllowed("not a url"))
    }

    @Test
    fun `resolution failure fails closed`() {
        val failing = UpstreamUrlGuard(resolve = { throw java.net.UnknownHostException("nope") })
        assertFalse(failing.isAllowed("https://does-not-resolve.invalid/audio"))
    }

    @Test
    fun `mixed resolution results are blocked if any address is private`() {
        val mixed = UpstreamUrlGuard(
            resolve = {
                arrayOf(
                    InetAddress.getByName("142.250.1.1"),
                    InetAddress.getByName("127.0.0.1"),
                )
            },
        )
        assertFalse(mixed.isAllowed("https://rebind.example/audio"))
    }

    @Test
    fun `test-only permissive mode allows a loopback http origin`() {
        val permissive = UpstreamUrlGuard(allowPrivateForTests = true)
        assertTrue(permissive.isAllowed("http://127.0.0.1:8080/audio"))
    }
}
