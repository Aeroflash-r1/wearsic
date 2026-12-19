package com.wearsic.app.data

import com.wearsic.app.util.Validation

/**
 * Pure parsing + validation of the phone's pairing pushes, kept out of the
 * listener service so the wire contract (including the keyless-LAN case) is
 * unit-testable without Google Play services.
 */
object PairingPayloads {

    data class Legacy(val url: String, val apiKey: String)
    data class Profile(val kind: String, val name: String, val url: String, val apiKey: String)

    /**
     * `<url>\n<key>`: the second line may be missing or empty on a server
     * without an API key (a supported LAN setup). The URL must always be
     * valid; a non-blank key must satisfy the key rules.
     */
    fun parseLegacy(bytes: ByteArray): Legacy? {
        val lines = String(bytes, Charsets.UTF_8)
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        val url = Validation.validateServerUrl(lines.getOrNull(0) ?: return null).getOrNull() ?: return null
        val rawKey = lines.getOrNull(1).orEmpty()
        val key = if (rawKey.isBlank()) "" else Validation.validateApiKey(rawKey).getOrNull() ?: return null
        return Legacy(url, key)
    }

    /**
     * One profile entry from `/wearsic/v1/profiles`: returns the normalized
     * (url, apiKey) or null when the entry is unusable. A blank key is valid.
     */
    fun validateProfile(url: String, apiKey: String): Pair<String, String>? {
        val validUrl = Validation.validateServerUrl(url).getOrNull() ?: return null
        val rawKey = apiKey.trim()
        val key = if (rawKey.isEmpty()) "" else Validation.validateApiKey(rawKey).getOrNull() ?: return null
        return validUrl to key
    }
}
