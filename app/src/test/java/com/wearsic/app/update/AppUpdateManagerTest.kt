package com.wearsic.app.update

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hardening of the APK download: the advertised checksum is authoritative
 * (a response header can only confirm it) and the streamed body is bounded.
 */
class AppUpdateManagerTest {

    @Test
    fun `checksum header may confirm but never override the advertised sha`() {
        val expected = "ab".repeat(32)
        assertEquals(expected, updateChecksum(expected, expected.uppercase()))
        assertEquals(expected, updateChecksum(expected, null))
        assertThrows(UpdateHttpException::class.java) {
            updateChecksum(expected, "cd".repeat(32))
        }
    }

    @Test
    fun `missing advertised checksum fails closed even when a header is present`() {
        assertThrows(UpdateHttpException::class.java) {
            updateChecksum(null, "ab".repeat(32))
        }
        assertThrows(UpdateHttpException::class.java) {
            updateChecksum("   ", "ab".repeat(32))
        }
    }

    @Test
    fun `streaming enforces the size cap and hashes what it writes`() = runTest {
        val data = ByteArray(1024) { it.toByte() }
        val out = ByteArrayOutputStream()
        val digest = MessageDigest.getInstance("SHA-256")

        val written = copyApkStreaming(ByteArrayInputStream(data), out, digest, maxBytes = 1024)

        assertEquals(1024L, written)
        assertTrue(out.toByteArray().contentEquals(data))
        val expected = MessageDigest.getInstance("SHA-256").apply { update(data) }.digest()
        assertTrue(digest.digest().contentEquals(expected))
    }

    @Test
    fun `streaming refuses a body past the cap`() = runTest {
        val out = ByteArrayOutputStream()
        val digest = MessageDigest.getInstance("SHA-256")
        var refused = false
        try {
            copyApkStreaming(
                ByteArrayInputStream(ByteArray(2048)),
                out,
                digest,
                maxBytes = 1024,
            )
        } catch (_: UpdateHttpException) {
            refused = true
        }
        assertTrue("an oversized APK must be refused", refused)
        assertTrue("nothing past the cap may be written", out.size() <= 1024)
    }

    @Test
    fun `resume prefix counts toward the cap`() = runTest {
        val out = ByteArrayOutputStream()
        val digest = MessageDigest.getInstance("SHA-256")
        var refused = false
        try {
            copyApkStreaming(
                ByteArrayInputStream(ByteArray(512)),
                out,
                digest,
                alreadyWritten = 800,
                maxBytes = 1024,
            )
        } catch (_: UpdateHttpException) {
            refused = true
        }
        assertTrue(refused)
    }
}
