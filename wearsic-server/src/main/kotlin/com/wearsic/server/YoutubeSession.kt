package com.wearsic.server

import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.slf4j.LoggerFactory

/**
 * AES-256-GCM encryption for the persisted YouTube cookie.
 *
 * The cookie is a full account credential (it carries SID/SAPISID), so it
 * must not sit in the SQLite settings table as plaintext: anyone who can
 * read `wearsic.db` would own the account. Values are stored as
 * `enc:v1:<base64(iv || ciphertext||tag)>` with a fresh 12-byte IV per
 * write. Legacy plaintext values (written before encryption existed) are
 * read as-is and re-encrypted on the next write/boot, so the upgrade is
 * automatic. A value that fails to decrypt (wrong/lost key, tampering)
 * yields null — the caller treats it as "no cookie" instead of sending a
 * garbled credential to YouTube.
 */
/**
 * Stable cache-key fragment for "which cookie produced this cached page".
 * Replaces `String.hashCode()` (32-bit): two different account cookies
 * colliding on a home/mixes/artist cache key would serve one account's
 * cached page under another's key. 16 hex chars of SHA-256 is ample for a
 * cache discriminator and never embeds the credential itself.
 */
internal fun cookieCacheKey(cookie: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(cookie.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
        .take(16)

internal object CookieCipher {
    const val PREFIX = "enc:v1:"
    const val KEY_BYTES = 32
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    fun isEncrypted(stored: String): Boolean = stored.startsWith(PREFIX)

    fun encrypt(plain: String, key: ByteArray): String? = try {
        require(key.size == KEY_BYTES)
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        PREFIX + Base64.getEncoder().encodeToString(iv + body)
    } catch (e: Exception) {
        null
    }

    /** Decrypts an [encrypt] output; legacy plaintext passes through unchanged. */
    fun decrypt(stored: String, key: ByteArray): String? {
        if (!isEncrypted(stored)) return stored
        return try {
            require(key.size == KEY_BYTES)
            val raw = Base64.getDecoder().decode(stored.removePrefix(PREFIX))
            require(raw.size > IV_BYTES)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(TAG_BITS, raw.copyOfRange(0, IV_BYTES)),
            )
            String(cipher.doFinal(raw.copyOfRange(IV_BYTES, raw.size)), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Holds the YouTube cookie used to avoid the "bot-challenged server IP"
 * problem noted in .env.example.
 *
 * Resolution order: WEARSIC_YOUTUBE_COOKIE env var on boot first, then the
 * (encrypted) value persisted in SQLite (settings table) from a previous
 * runtime update — matching the original server, where
 * POST /api/config/youtube-cookie saved the cookie and it survived
 * restarts. The persisted copy is AES-256-GCM encrypted at rest
 * ([CookieCipher]); the key comes from WEARSIC_COOKIE_ENCRYPTION_KEY
 * (base64, 32 bytes) when set, else a generated `cookie.key` file in the
 * state dir. If no key can be obtained the cookie still works for the
 * running session but is NOT persisted — persistence fails closed rather
 * than silently writing plaintext.
 */
object YoutubeSession {

    private val log = LoggerFactory.getLogger("youtube-session")

    private fun envFallbackCookie(): String? =
        System.getenv("WEARSIC_YOUTUBE_COOKIE")?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * The env cookie, normalised to a bare header when usable. A mangled
     * env copy (e.g. a JSON export whose lines an old paste path joined
     * with "; ") must not shadow the good persisted cookie, so anything
     * that is neither a login cookie nor a plausible bare header yields
     * null and init() falls back to the persisted value.
     */
    internal fun usableEnvCookie(raw: String): String? {
        YouTubeAccountService.normalizeCookie(raw)?.let { return it }
        // Visitor-only header (no login markers): still useful against the
        // bot-challenge, so accept a plausible bare header as-is.
        val text = raw.trim()
        val plausibleHeader = text.contains('=') && !text.contains('"') &&
            !text.startsWith("[") && !text.startsWith("{") && !text.contains(": ")
        return text.takeIf { plausibleHeader }
    }

    private val cookieRef = AtomicReference<String?>(null)

    @Volatile
    private var store: Database? = null

    @Volatile
    private var stateDirFile: File? = null

    @Volatile
    private var cipherKey: ByteArray? = null

    /**
     * Call once at startup, after the [Database] exists: resolves the cookie
     * (env var wins over the persisted value) and backfills the DB with the
     * effective value so a runtime update survives restarts. The backfill
     * also upgrades a legacy plaintext value to encrypted form.
     */
    fun init(database: Database, stateDir: File? = null) {
        store = database
        // A new state dir means a new key file: drop any cached key so the
        // resolver re-reads (or generates) the key for THIS directory.
        if (stateDir?.absolutePath != stateDirFile?.absolutePath) cipherKey = null
        stateDirFile = stateDir
        val persisted = database.getSetting("youtube_cookie")?.trim()?.takeIf { it.isNotEmpty() }
        val persistedCookie = persisted?.let { decryptPersisted(it) }
        val envCookie = envFallbackCookie()
        val effective = envCookie?.let { usableEnvCookie(it) }
            ?: persistedCookie?.let { YouTubeAccountService.normalizeCookie(it) ?: it }
        if (envCookie != null && effective == null) {
            log.error(
                "WEARSIC_YOUTUBE_COOKIE is set but is not a usable cookie " +
                    "and no persisted cookie exists — treating as signed out; " +
                    "paste the cookie again to reconnect",
            )
        }
        if (persisted != null && effective == null) {
            log.error(
                "Stored YouTube cookie could not be decrypted (key missing/changed?) — " +
                    "treating as signed out; paste the cookie again to reconnect",
            )
        }
        cookieRef.set(effective)
        if (effective != null) persistEncrypted(effective)
    }

    var cookie: String?
        get() = cookieRef.get()
        set(value) {
            val trimmed = value?.trim()?.takeIf { it.isNotEmpty() }
            cookieRef.set(trimmed)
            val db = store ?: return
            if (trimmed == null) {
                db.setSetting("youtube_cookie", "")
            } else if (!persistEncrypted(trimmed)) {
                log.error(
                    "YouTube cookie is active for this session but was NOT persisted " +
                        "(no encryption key available) — it will be lost on restart",
                )
            }
        }

    fun hasCookie(): Boolean = cookie != null

    /** Encrypts with the resolved key and writes to the settings table. */
    private fun persistEncrypted(plain: String): Boolean {
        val db = store ?: return false
        val key = resolveKey() ?: return false
        val encrypted = CookieCipher.encrypt(plain, key) ?: return false
        db.setSetting("youtube_cookie", encrypted)
        return true
    }

    private fun decryptPersisted(stored: String): String? {
        if (!CookieCipher.isEncrypted(stored)) return stored // legacy plaintext migration
        val key = resolveKey() ?: return null
        return CookieCipher.decrypt(stored, key)
    }

    /**
     * The AES key: WEARSIC_COOKIE_ENCRYPTION_KEY (base64, 32 bytes) wins;
     * otherwise a generated key file in the state dir. Null when neither
     * can be produced/read — callers then refuse to persist (fail closed).
     * The key is cached after the first successful resolution.
     */
    private fun resolveKey(): ByteArray? {
        cipherKey?.let { return it }
        val fromEnv = System.getenv("WEARSIC_COOKIE_ENCRYPTION_KEY")?.trim()?.takeIf { it.isNotEmpty() }
        if (fromEnv != null) {
            val decoded = runCatching { Base64.getDecoder().decode(fromEnv) }.getOrNull()
            if (decoded == null || decoded.size != CookieCipher.KEY_BYTES) {
                log.error(
                    "WEARSIC_COOKIE_ENCRYPTION_KEY must be base64 for exactly " +
                        "${CookieCipher.KEY_BYTES} bytes — cookie persistence disabled",
                )
                return null
            }
            cipherKey = decoded
            return decoded
        }
        val dir = stateDirFile ?: defaultStateDir() ?: return null
        val keyFile = File(dir, "cookie.key")
        if (keyFile.isFile) {
            val decoded = runCatching {
                Base64.getDecoder().decode(keyFile.readText().trim())
            }.getOrNull()
            if (decoded == null || decoded.size != CookieCipher.KEY_BYTES) {
                log.error("Cookie key file ${keyFile.path} is invalid — cookie persistence disabled")
                return null
            }
            // Tighten an existing key file that is group/other-readable
            // (e.g. created by an older build or a manual copy): the key
            // decrypts the account cookie, so 0600 is the floor.
            runCatching {
                val perms = java.nio.file.Files.getPosixFilePermissions(keyFile.toPath())
                val ownerOnly = setOf(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                )
                if (perms != ownerOnly) {
                    log.warn(
                        "cookie.key permissions were {} — tightening to owner-only (0600).",
                        perms,
                    )
                    java.nio.file.Files.setPosixFilePermissions(keyFile.toPath(), ownerOnly)
                }
            }
            cipherKey = decoded
            // The generated key file lives in the same state dir as
            // wearsic.db: stealing both defeats at-rest encryption. Warn
            // once per process (this branch runs once — the key is cached
            // above) so operators know to move the key into the environment.
            log.warn(
                "Using generated cookie.key next to the database. For stronger " +
                    "at-rest protection set WEARSIC_COOKIE_ENCRYPTION_KEY in the " +
                    "environment so the key is not stored beside wearsic.db.",
            )
            return decoded
        }
        return try {
            dir.mkdirs()
            val key = ByteArray(CookieCipher.KEY_BYTES).also { SecureRandom().nextBytes(it) }
            keyFile.writeText(Base64.getEncoder().encodeToString(key) + "\n")
            runCatching {
                java.nio.file.Files.setPosixFilePermissions(
                    keyFile.toPath(),
                    setOf(
                        java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                        java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                    ),
                )
            }
            cipherKey = key
            key
        } catch (e: Exception) {
            log.error("Could not create cookie key file in ${dir.path}: ${e.message} — cookie persistence disabled")
            null
        }
    }

    /** `<db parent>/wearsic-state` when an explicit state dir was not given. */
    private fun defaultStateDir(): File? {
        val dbPath = store?.dbPath ?: return null
        if (dbPath == ":memory:") return null
        val parent = File(dbPath).absoluteFile.parentFile ?: return null
        return File(parent, "wearsic-state")
    }

    /**
     * Browser account index (authuser) the cookie belongs to. A browser
     * signed into several Google accounts needs X-Goog-AuthUser to pick the
     * right one; 0 is the default and the only value for single-account
     * users. Discovered when the cookie is validated, persisted here.
     */
    @Volatile
    var authUser: Int = 0

    fun initAuthUser(database: Database) {
        authUser = database.getSetting("youtube_authuser")?.toIntOrNull()?.coerceIn(0, 9) ?: 0
    }

    fun persistAuthUser(value: Int) {
        authUser = value.coerceIn(0, 9)
        store?.setSetting("youtube_authuser", authUser.toString())
    }
}
