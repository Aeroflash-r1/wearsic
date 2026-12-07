package com.wearsic.server

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReleaseSignerTest {

    @Test
    fun `sign then verify roundtrips`() {
        val pair = ReleaseSigner.generateKeyPair()
        val pubB64 = ReleaseSigner.publicKeyBase64(pair)
        val data = "wearsic-engine-package".toByteArray()

        // Signing needs the PKCS#8 PEM of the private key.
        val pem = "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getEncoder().encodeToString(pair.private.encoded) +
            "\n-----END PRIVATE KEY-----"
        val sig = ReleaseSigner.sign(data, pem)

        assertTrue(sig.size == 64, "Ed25519 signature must be 64 bytes")
        assertTrue(ReleaseSigner.verify(data, sig, pubB64))
    }

    @Test
    fun `tampered data fails verification`() {
        val pair = ReleaseSigner.generateKeyPair()
        val pubB64 = ReleaseSigner.publicKeyBase64(pair)
        val data = "original-package".toByteArray()
        val pem = "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getEncoder().encodeToString(pair.private.encoded) +
            "\n-----END PRIVATE KEY-----"
        val sig = ReleaseSigner.sign(data, pem)

        assertFalse(ReleaseSigner.verify("tampered-package".toByteArray(), sig, pubB64))
        val flipped = sig.copyOf().apply { this[0] = (this[0].toInt() xor 0x01).toByte() }
        assertFalse(ReleaseSigner.verify(data, flipped, pubB64))
    }

    @Test
    fun `wrong key fails verification`() {
        val alice = ReleaseSigner.generateKeyPair()
        val mallory = ReleaseSigner.generateKeyPair()
        val data = "package".toByteArray()
        val pem = "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getEncoder().encodeToString(mallory.private.encoded) +
            "\n-----END PRIVATE KEY-----"
        val sig = ReleaseSigner.sign(data, pem)

        assertFalse(ReleaseSigner.verify(data, sig, ReleaseSigner.publicKeyBase64(alice)))
    }

    @Test
    fun `streaming verification matches the byte-array variant`() {
        val pair = ReleaseSigner.generateKeyPair()
        val pubB64 = ReleaseSigner.publicKeyBase64(pair)
        val data = ByteArray(200_000) { (it * 31).toByte() }
        val pem = "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getEncoder().encodeToString(pair.private.encoded) +
            "\n-----END PRIVATE KEY-----"
        val sig = ReleaseSigner.sign(data, pem)

        assertTrue(ReleaseSigner.verify(java.io.ByteArrayInputStream(data), sig, pubB64))
        assertFalse(
            ReleaseSigner.verify(
                java.io.ByteArrayInputStream(data.copyOf().apply { this[100] = 0 }),
                sig,
                pubB64,
            )
        )
        // The streaming overload must not close a caller-owned stream.
        var closed = false
        val stream = object : java.io.ByteArrayInputStream(data) {
            override fun close() {
                closed = true
                super.close()
            }
        }
        ReleaseSigner.verify(stream, sig, pubB64)
        assertFalse(closed, "caller-owned stream must stay open")

        val file = java.nio.file.Files.createTempFile("wearsic-signer", ".bin").toFile()
        try {
            file.writeBytes(data)
            assertTrue(ReleaseSigner.verify(file, sig, pubB64))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `embedded production public key is a well-formed raw Ed25519 key`() {
        val raw = Base64.getDecoder().decode(EngineUpdater.PUBLIC_KEY_BASE64)
        assertTrue(raw.size == 32, "pinned public key must be raw 32 bytes")
        // It must be usable for verification (construct the same X.509 wrap
        // the updater uses) — even against a deliberately wrong signature.
        val pair = ReleaseSigner.generateKeyPair()
        val data = "probe".toByteArray()
        val pem = "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getEncoder().encodeToString(pair.private.encoded) +
            "\n-----END PRIVATE KEY-----"
        val sig = ReleaseSigner.sign(data, pem)
        assertFalse(ReleaseSigner.verify(data, sig, EngineUpdater.PUBLIC_KEY_BASE64))
    }
}
