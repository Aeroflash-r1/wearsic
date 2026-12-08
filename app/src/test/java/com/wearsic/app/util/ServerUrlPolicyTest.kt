package com.wearsic.app.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The LAN-only cleartext policy: plain http may only target the local
 * network; every public domain/IP must use https. This is the rule enforced
 * by both URL validation and the OkHttp interceptor.
 */
class ServerUrlPolicyTest {

    @Test
    fun `localhost and mDNS names are local`() {
        assertTrue(ServerUrlPolicy.isLocalNetworkHost("localhost"))
        assertTrue(ServerUrlPolicy.isLocalNetworkHost("wearsic.local"))
        assertTrue(ServerUrlPolicy.isLocalNetworkHost("my-watch.localhost"))
        assertTrue(ServerUrlPolicy.isLocalNetworkHost("wearsic"))
    }

    @Test
    fun `loopback and rfc1918 ipv4 literals are local`() {
        for (host in listOf(
            "127.0.0.1", "127.9.9.9", "10.0.0.1", "172.16.0.1", "172.31.255.255",
            "192.168.1.42", "169.254.10.20", "100.64.0.1", "100.127.255.254",
        )) {
            assertTrue("$host must be local", ServerUrlPolicy.isLocalNetworkHost(host))
        }
    }

    @Test
    fun `ipv6 loopback link-local and ula are local`() {
        assertTrue(ServerUrlPolicy.isLocalNetworkHost("::1"))
        assertTrue(ServerUrlPolicy.isLocalNetworkHost("fe80::1"))
        assertTrue(ServerUrlPolicy.isLocalNetworkHost("fd00::1"))
        assertTrue(ServerUrlPolicy.isLocalNetworkHost("[::1]"))
    }

    @Test
    fun `public domains and public ips are not local`() {
        for (host in listOf(
            "example.com", "api.openai.com", "8.8.8.8", "203.0.113.5",
            "172.32.0.1", "192.169.1.1", "2001:4860:4860::8888",
        )) {
            assertFalse("$host must be public", ServerUrlPolicy.isLocalNetworkHost(host))
        }
    }

    @Test
    fun `numeric ipv4 shorthands are never local hostnames`() {
        // OkHttp canonicalizes these to real IPv4 addresses; "134744072" is
        // 8.8.8.8 and "0x08080808" is the same public address.
        assertFalse(ServerUrlPolicy.isLocalNetworkHost("134744072"))
        assertFalse(ServerUrlPolicy.isLocalNetworkHost("0x08080808"))
        // Leading-zero octets are read differently by URI and OkHttp.
        assertFalse(ServerUrlPolicy.isLocalNetworkHost("010.0.0.1"))
        // A plain single-label LAN name still works.
        assertTrue(ServerUrlPolicy.isLocalNetworkHost("wearsic"))
    }

    @Test
    fun `cleartext is only allowed for local hosts`() {
        assertTrue(ServerUrlPolicy.isCleartextAllowed("http", "192.168.1.5"))
        assertTrue(ServerUrlPolicy.isCleartextAllowed("http", "localhost"))
        assertFalse(ServerUrlPolicy.isCleartextAllowed("http", "example.com"))
        assertFalse(ServerUrlPolicy.isCleartextAllowed("http", "8.8.8.8"))
        assertTrue(ServerUrlPolicy.isCleartextAllowed("https", "example.com"))
    }
}
