package com.wearsic.server

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CookieCipherTest {

    private val key = ByteArray(32) { (it * 7 + 3).toByte() }
    private val otherKey = ByteArray(32) { (it * 13 + 1).toByte() }

    @Test
    fun `round-trip restores the cookie`() {
        val plain = "SID=abc123; SAPISID=def456; HSID=ghi789"
        val encrypted = CookieCipher.encrypt(plain, key)
        checkNotNull(encrypted)
        assertTrue(CookieCipher.isEncrypted(encrypted))
        assertFalse(encrypted.contains("abc123"))
        assertEquals(plain, CookieCipher.decrypt(encrypted, key))
    }

    @Test
    fun `each encryption uses a fresh IV`() {
        val a = CookieCipher.encrypt("SID=x", key)
        val b = CookieCipher.encrypt("SID=x", key)
        assertNotEquals(a, b)
    }

    @Test
    fun `wrong key fails closed with null`() {
        val encrypted = CookieCipher.encrypt("SID=secret", key)
        checkNotNull(encrypted)
        assertNull(CookieCipher.decrypt(encrypted, otherKey))
    }

    @Test
    fun `tampered ciphertext fails closed with null`() {
        val encrypted = CookieCipher.encrypt("SID=secret", key)
        checkNotNull(encrypted)
        val tampered = encrypted.dropLast(4) + "AAAA"
        assertNull(CookieCipher.decrypt(tampered, key))
    }

    @Test
    fun `garbage values fail closed with null`() {
        assertNull(CookieCipher.decrypt("enc:v1:not-base64!!!", key))
        assertNull(CookieCipher.decrypt("enc:v1:", key))
        assertNull(CookieCipher.encrypt("SID=x", ByteArray(16)))
        assertNull(CookieCipher.decrypt("enc:v1:AAAA", ByteArray(16)))
    }

    @Test
    fun `legacy plaintext passes through for migration`() {
        val legacy = "SID=old-plaintext; SAPISID=old-too"
        assertFalse(CookieCipher.isEncrypted(legacy))
        assertEquals(legacy, CookieCipher.decrypt(legacy, key))
    }

    @Test
    fun `session persists encrypted and reloads the same cookie`() {
        val dir = java.nio.file.Files.createTempDirectory("cookie-session-test").toFile()
        try {
            val db = Database(java.io.File(dir, "test.db").absolutePath)
            YoutubeSession.init(db, dir)
            YoutubeSession.cookie = "SID=persisted; SAPISID=also-persisted"
            val raw = db.getSetting("youtube_cookie") ?: ""
            assertTrue(CookieCipher.isEncrypted(raw), "stored value must be encrypted, was: $raw")
            assertFalse(raw.contains("persisted"))

            // Simulate a restart: a fresh init reads the encrypted row back
            // (without clearing first — clearing persists an empty value).
            YoutubeSession.init(db, dir)
            assertEquals("SID=persisted; SAPISID=also-persisted", YoutubeSession.cookie)
        } finally {
            YoutubeSession.cookie = null
            dir.deleteRecursively()
        }
    }

    @Test
    fun `legacy plaintext row is upgraded on init`() {
        val dir = java.nio.file.Files.createTempDirectory("cookie-migrate-test").toFile()
        try {
            val db = Database(java.io.File(dir, "test.db").absolutePath)
            db.setSetting("youtube_cookie", "SID=legacy-plain")
            YoutubeSession.init(db, dir)
            assertEquals("SID=legacy-plain", YoutubeSession.cookie)
            val raw = db.getSetting("youtube_cookie") ?: ""
            assertTrue(CookieCipher.isEncrypted(raw), "legacy row must be re-encrypted at boot")
        } finally {
            YoutubeSession.cookie = null
            dir.deleteRecursively()
        }
    }

    @Test
    fun `key file is created once and reused`() {
        val dir = java.nio.file.Files.createTempDirectory("cookie-key-test").toFile()
        try {
            val db = Database(java.io.File(dir, "test.db").absolutePath)
            YoutubeSession.init(db, dir)
            YoutubeSession.cookie = "SID=one"
            val keyFile = java.io.File(dir, "cookie.key")
            assertTrue(keyFile.isFile)
            val firstKey = keyFile.readText().trim()
            assertEquals(32, Base64.getDecoder().decode(firstKey).size)

            YoutubeSession.cookie = "SID=two"
            assertEquals(firstKey, keyFile.readText().trim())
        } finally {
            YoutubeSession.cookie = null
            dir.deleteRecursively()
        }
    }
}
