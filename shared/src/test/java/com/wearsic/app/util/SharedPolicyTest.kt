package com.wearsic.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * First tests for the :shared module: the pure URL/input policy that the
 * watch's HTTP layer and API client rely on. These pin the security rules
 * (cleartext only on local networks, strict track/API-key shapes) without
 * needing Android or a network.
 */
class SharedPolicyTest {

    @Test
    fun `cleartext http is allowed only on local networks`() {
        assertTrue(ServerUrlPolicy.isCleartextAllowed("http", "localhost"))
        assertTrue(ServerUrlPolicy.isCleartextAllowed("http", "192.168.1.41"))
        assertTrue(ServerUrlPolicy.isCleartextAllowed("http", "10.0.0.2"))
        assertTrue(ServerUrlPolicy.isCleartextAllowed("http", "wearsic"))
        assertTrue(ServerUrlPolicy.isCleartextAllowed("http", "watch.local"))
        assertFalse(ServerUrlPolicy.isCleartextAllowed("http", "example.com"))
        assertFalse(ServerUrlPolicy.isCleartextAllowed("http", "8.8.8.8"))
        // https is always fine, whatever the host.
        assertTrue(ServerUrlPolicy.isCleartextAllowed("https", "example.com"))
    }

    @Test
    fun `validateTrackId accepts YouTube ids and rejects path tricks`() {
        assertTrue(Validation.validateTrackId("dQw4w9WgXcQ").isSuccess)
        assertTrue(Validation.validateTrackId("local-track_1").isSuccess)
        assertTrue(Validation.validateTrackId("").isFailure)
        assertTrue(Validation.validateTrackId("../etc/passwd").isFailure)
        assertTrue(Validation.validateTrackId("a/b").isFailure)
        // 11 chars must match the YouTube id alphabet.
        assertTrue(Validation.validateTrackId("abc def ghi").isFailure)
        assertTrue(Validation.validateTrackId("a".repeat(129)).isFailure)
    }

    @Test
    fun `validateApiKey enforces the 8 to 256 character window`() {
        assertTrue(Validation.validateApiKey("").isFailure)
        assertTrue(Validation.validateApiKey("short").isFailure)
        assertTrue(Validation.validateApiKey("12345678").isSuccess)
        assertTrue(Validation.validateApiKey("k".repeat(256)).isSuccess)
        assertTrue(Validation.validateApiKey("k".repeat(257)).isFailure)
    }

    @Test
    fun `validateServerUrl accepts http on LAN and https everywhere`() {
        assertTrue(Validation.validateServerUrl("http://192.168.1.41:8080").isSuccess)
        assertTrue(Validation.validateServerUrl("https://music.example.com").isSuccess)
        assertNotEquals(
            "http://192.168.1.41:8080/",
            Validation.validateServerUrl("http://192.168.1.41:8080/").getOrThrow(),
        )
        assertTrue(Validation.validateServerUrl("ftp://example.com").isFailure)
        assertTrue(Validation.validateServerUrl("not a url").isFailure)
    }
}
