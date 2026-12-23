package com.wearsic.app.media

import android.content.SharedPreferences
import com.wearsic.app.model.Track
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.json.JSONArray

/**
 * On-disk shape of one saved queue entry.
 *
 * Field names/types deliberately match the legacy org.json format 1:1
 * (non-null strings, "" for absent artwork/channel): kotlinx writes this,
 * and an older build's org.json reader (`optString`/`optLong`) can still
 * read it after a downgrade. Conversely this reader decodes legacy
 * org.json payloads directly (every field has a default), with the
 * org.json parser kept as a second-chance fallback for anything the
 * strict decoder rejects.
 */
@Serializable
internal data class SavedTrack(
    val id: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val artworkUrl: String = "",
    val durationMs: Long = 0L,
    val mediaUri: String = "",
    val artistChannelId: String = "",
) {
    fun toTrack(): Track = Track(
        id = id,
        title = title,
        artist = artist,
        album = album,
        artworkUrl = artworkUrl.takeIf { it.isNotEmpty() },
        durationMs = durationMs,
        mediaUri = mediaUri,
        artistChannelId = artistChannelId.takeIf { it.isNotEmpty() },
    )

    companion object {
        fun from(track: Track): SavedTrack = SavedTrack(
            id = track.id,
            title = track.title,
            artist = track.artist,
            album = track.album,
            artworkUrl = track.artworkUrl ?: "",
            durationMs = track.durationMs,
            mediaUri = track.mediaUri,
            artistChannelId = track.artistChannelId ?: "",
        )
    }
}

internal data class SavedQueue(
    val tracks: List<Track>,
    val index: Int,
    val positionMs: Long,
    val isPlaying: Boolean = false,
)

/**
 * Persists the playback queue snapshot (SharedPreferences
 * `wearsic_playback_queue`) so a cold start / tile tap after recents can
 * restore the session. Extracted from WearsicPlaybackController, which
 * owns WHEN to snapshot (structural-key dedupe); this owns HOW (format).
 * Best-effort by design: every failure is swallowed to "no snapshot".
 */
internal class PlaybackQueueStore(private val prefs: SharedPreferences) {

    private val json = Json { ignoreUnknownKeys = true }

    fun save(tracks: List<Track>, index: Int, positionMs: Long, isPlaying: Boolean = false) {
        try {
            val saved = tracks.map(SavedTrack::from)
            prefs.edit()
                .putString(KEY_QUEUE, json.encodeToString(saved))
                .putInt(KEY_INDEX, index)
                .putLong(KEY_POSITION_MS, positionMs)
                .putBoolean(KEY_IS_PLAYING, isPlaying)
                .apply()
        } catch (_: Exception) {
            // Best-effort: a failed snapshot just means cold restore skips.
        }
    }

    fun load(): SavedQueue? {
        val raw = prefs.getString(KEY_QUEUE, null) ?: return null
        val tracks = decodeNew(raw) ?: decodeLegacy(raw) ?: return null
        if (tracks.isEmpty()) return null
        return SavedQueue(
            tracks = tracks,
            index = prefs.getInt(KEY_INDEX, 0),
            positionMs = prefs.getLong(KEY_POSITION_MS, 0L),
            isPlaying = prefs.getBoolean(KEY_IS_PLAYING, false),
        )
    }

    /** Current format (kotlinx). Also decodes legacy payloads — same shape. */
    private fun decodeNew(raw: String): List<Track>? = try {
        json.decodeFromString<List<SavedTrack>>(raw)
            .map(SavedTrack::toTrack)
            .filter { it.id.isNotBlank() && it.mediaUri.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    /** Pre-kotlinx org.json format, kept verbatim as a second-chance reader. */
    private fun decodeLegacy(raw: String): List<Track>? = try {
        val arr = JSONArray(raw)
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Track(
                id = o.optString("id"),
                title = o.optString("title"),
                artist = o.optString("artist"),
                album = o.optString("album"),
                artworkUrl = o.optString("artworkUrl").takeIf { it.isNotEmpty() },
                durationMs = o.optLong("durationMs"),
                mediaUri = o.optString("mediaUri"),
                artistChannelId = o.optString("artistChannelId").takeIf { it.isNotEmpty() },
            )
        }.filter { it.id.isNotBlank() && it.mediaUri.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val KEY_QUEUE = "queue"
        const val KEY_INDEX = "index"
        const val KEY_POSITION_MS = "positionMs"
        const val KEY_IS_PLAYING = "isPlaying"
    }
}
