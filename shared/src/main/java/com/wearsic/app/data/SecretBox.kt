package com.wearsic.app.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * At-rest encryption for the secrets that live in DataStore: the server
 * API key and the saved server profiles (which contain API keys).
 *
 * Format (value-level, inside the existing preferences):
 *  - `enc:v1:<base64(iv || ciphertext+tag)>` — AES-256-GCM under an
 *    AndroidKeyStore key that never leaves the secure hardware/enclave.
 *  - `plain:v1:<text>` — explicit fallback used ONLY when the keystore is
 *    unavailable (emulators without a keystore, Robolectric): the value
 *    stays functional instead of silently vanishing, and is recognisable
 *    as unencrypted rather than masquerading as encrypted.
 *  - anything else — legacy plaintext written before this existed;
 *    read through as-is and re-encoded on the next write.
 *
 * A decrypt failure (key invalidated/lost) yields "" — callers treat that
 * as "not configured" and the user re-enters the secret, instead of the
 * app sending a garbled credential to the server forever.
 *
 * Backup exclusion already keeps the whole DataStore file off cloud
 * backup (see res/xml/backup_rules.xml); this protects the file at rest
 * on the device itself.
 */
object SecretBox {

    private const val KEY_ALIAS = "wearsic_secrets_v1"
    private const val ENC_PREFIX = "enc:v1:"
    private const val PLAIN_PREFIX = "plain:v1:"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    @Volatile
    private var cachedKey: SecretKey? = null

    /** Encrypts for storage; falls back to the explicit plain: marker. */
    fun encodeSecret(plain: String): String = encrypt(plain) ?: (PLAIN_PREFIX + plain)

    /** Decodes a stored value (any of the three formats above). "" when absent/undecryptable. */
    fun decodeSecret(stored: String?): String {
        if (stored.isNullOrEmpty()) return ""
        return when {
            stored.startsWith(ENC_PREFIX) -> decrypt(stored.removePrefix(ENC_PREFIX)) ?: ""
            stored.startsWith(PLAIN_PREFIX) -> stored.removePrefix(PLAIN_PREFIX)
            else -> stored // legacy plaintext
        }
    }

    private fun encrypt(plain: String): String? = try {
        val key = key() ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        ENC_PREFIX + Base64.encodeToString(iv + ct, Base64.NO_WRAP)
    } catch (_: Exception) {
        null
    }

    private fun decrypt(payloadBase64: String): String? {
        return try {
            val key = key() ?: return null
            val raw = Base64.decode(payloadBase64, Base64.NO_WRAP)
            if (raw.size <= IV_BYTES) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(TAG_BITS, raw.copyOfRange(0, IV_BYTES)),
            )
            String(cipher.doFinal(raw.copyOfRange(IV_BYTES, raw.size)), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun key(): SecretKey? {
        cachedKey?.let { return it }
        return synchronized(this) {
            cachedKey ?: loadOrCreateKey().also { cachedKey = it }
        }
    }

    private fun loadOrCreateKey(): SecretKey? = try {
        val store = KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        (store.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
            ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build(),
                )
            }.generateKey()
    } catch (_: Exception) {
        null
    }
}
