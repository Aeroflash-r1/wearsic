package com.wearsic.app.data

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import com.wearsic.app.WearsicApp
import com.wearsic.app.model.HandoffPayload
import com.wearsic.app.network.WearsicHttp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Receives the phone's pushes over the Wear OS Data Layer.
 *
 * Message contracts (kept in sync with the phone's WatchPairing):
 *   path    = /wearsic/pairing
 *   payload = "<serverUrl>\n<apiKey>" (UTF-8, legacy; a blank key means a
 *             keyless LAN server and is valid)
 *
 *   path    = /wearsic/v1/profiles
 *   payload = ProfilesPayload JSON (LAN + public addresses of one server)
 *
 *   path    = /wearsic/v1/handoff
 *   payload = HandoffPayload JSON (queue sent from the phone)
 *
 * Same all-or-nothing validation as the Settings screen and the adb
 * pairing file: the URL must be valid, and a non-blank key must pass the key
 * rules, before anything is written — so a malformed push can never leave the
 * watch half-configured while a keyless LAN server can still be paired. The
 * profile message is additive: it upserts saved profiles and switches the
 * active server when the watch has none, already uses one of these URLs, or
 * the phone explicitly asks. A watch pointed at someone else's server keeps
 * its setting. The older paths (adb `wearsic pair`, wearsic://setup deep
 * link, manual entry) keep working unchanged.
 */
class PairingMessageService : WearableListenerService() {

    override fun onMessageReceived(messageEvent: MessageEvent) {
        when (messageEvent.path) {
            PATH -> onLegacyPairing(messageEvent)
            PROFILES_PATH -> onProfiles(messageEvent)
            HANDOFF_PATH -> onHandoff(messageEvent)
        }
    }

    private fun onLegacyPairing(messageEvent: MessageEvent) {
        // A missing or empty key line is a server WITHOUT an API key (a
        // supported LAN setup). Requiring a key here rejected every keyless
        // server while the phone reported "sent", so pairing looked broken.
        val parsed = PairingPayloads.parseLegacy(messageEvent.data)
        if (parsed == null) {
            finish("Pairing rejected: invalid address or key")
            return
        }
        runBlocking {
            val prefs = WearsicPreferencesRepository(applicationContext)
            prefs.saveServerUrl(parsed.url)
            prefs.saveApiKey(parsed.apiKey)?.let { applied ->
                WearsicHttp.setApiKey(applied)
                WearsicHttp.setServerBaseUrl(parsed.url)
            }
        }
        Log.i(TAG, "Paired from phone: server=${parsed.url.take(60)}")
        finish("Paired with server")
    }

    @Serializable
    private data class ProfilesPayload(
        val serverId: String = "",
        val serverName: String = "Wearsic",
        val profiles: List<ProfileEntry> = emptyList(),
        val activate: Boolean = false,
    )

    @Serializable
    private data class ProfileEntry(
        val kind: String = "",
        val name: String = "",
        val url: String = "",
        val apiKey: String = "",
    )

    private fun onProfiles(messageEvent: MessageEvent) {
        val payload = runCatching {
            json.decodeFromString<ProfilesPayload>(String(messageEvent.data, Charsets.UTF_8))
        }.getOrNull()
        if (payload == null || payload.serverId.isBlank()) {
            finish("Server profiles rejected")
            return
        }
        val valid = payload.profiles.mapNotNull { entry ->
            val (url, key) = PairingPayloads.validateProfile(entry.url, entry.apiKey) ?: return@mapNotNull null
            ServerProfile(
                id = "${payload.serverId}:${entry.kind.ifBlank { "server" }}",
                name = entry.name.ifBlank { payload.serverName },
                url = url,
                apiKey = key,
            )
        }.distinctBy { it.url.trimEnd('/') }
        if (valid.isEmpty()) {
            finish("Server profiles rejected: invalid address or key")
            return
        }
        var outcome = "Server profiles saved"
        runBlocking {
            val prefs = WearsicPreferencesRepository(applicationContext)
            val existing = prefs.serverProfilesFlow.first()
            val currentUrl = prefs.serverUrlFlow.first().trimEnd('/')
            // Replace this server's previous profiles (its URL can change,
            // e.g. a rotated tunnel) and any profile pointing at the same URL.
            existing.filter { profile ->
                profile.id.startsWith("${payload.serverId}:") ||
                    valid.any { it.url.trimEnd('/') == profile.url.trimEnd('/') }
            }.forEach { prefs.deleteProfile(it.id) }
            valid.forEach { prefs.saveProfile(it) }

            val preferred = valid.firstOrNull { it.url.trimEnd('/') == currentUrl } ?: valid.first()
            val currentIsOurs = currentUrl.isBlank() || valid.any { it.url.trimEnd('/') == currentUrl }
            if (payload.activate || currentIsOurs) {
                val switched = preferred.url.trimEnd('/') != currentUrl
                prefs.saveServerUrl(preferred.url)
                prefs.saveApiKey(preferred.apiKey)?.let { applied ->
                    WearsicHttp.setApiKey(applied)
                    WearsicHttp.setServerBaseUrl(preferred.url)
                }
                outcome = if (switched) "Switched to ${preferred.name}" else "Server profile updated"
            }
        }
        Log.i(TAG, "Profiles from phone: server=${payload.serverId.take(12)} count=${valid.size}")
        finish(outcome)
    }

    /** Plays a queue handed over from the phone, paused when the phone was paused. */
    private fun onHandoff(messageEvent: MessageEvent) {
        val payload = runCatching {
            json.decodeFromString<HandoffPayload>(String(messageEvent.data, Charsets.UTF_8))
        }.getOrNull() ?: return
        if (payload.from == "watch" || payload.tracks.isEmpty()) return
        val server = payload.serverUrl.ifBlank {
            runBlocking { WearsicPreferencesRepository(applicationContext).serverUrlFlow.first() }
        }
        val rawTracks = payload.tracks.map { it.toTrack(server) }.filter { it.mediaUri.isNotBlank() }
        val repo = (application as? com.wearsic.app.WearsicApp)?.container?.downloadRepository
        val tracks = if (repo != null) {
            runBlocking(kotlinx.coroutines.Dispatchers.IO) { rawTracks.map { t -> repo.getDownloadedTrack(t.id) ?: t } }
        } else rawTracks
        if (tracks.isEmpty()) return
        val controller = (application as? WearsicApp)?.container?.playbackController ?: return
        val index = payload.index.coerceIn(0, tracks.lastIndex)
        // The controller exposes a MediaController: all calls must run on the
        // main thread, not on this WearableListenerService binder thread.
        Handler(Looper.getMainLooper()).post {
            controller.playTracks(tracks, index)
            if (payload.positionMs > 0L) controller.seekTo(payload.positionMs)
            if (!payload.playing) controller.pause()
        }
        Log.i(TAG, "Handoff from phone: ${tracks.size} tracks at $index")
        finish("Playing from phone")
    }

    /** Shows a toast with the outcome. */
    private fun finish(text: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(applicationContext, text, Toast.LENGTH_SHORT).show()
        }
    }

    private companion object {
        const val TAG = "WearsicPairing"
        const val PATH = "/wearsic/pairing"
        const val PROFILES_PATH = "/wearsic/v1/profiles"
        const val HANDOFF_PATH = "/wearsic/v1/handoff"
        val json = Json { ignoreUnknownKeys = true }
    }
}
