package com.wearsic.app.model

import kotlinx.serialization.Serializable

/**
 * One track in a device handoff. Deliberately excludes the local media URI:
 * a file that exists on the sending device is meaningless on the receiver,
 * so it rebuilds a stream URL from [track] and the payload's server URL.
 */
@Serializable
data class HandoffTrack(
    val id: String,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val artworkUrl: String? = null,
    val durationMs: Long = 0L,
    val artistChannelId: String? = null,
) {
    fun toTrack(serverUrl: String): Track = Track(
        id = id,
        title = title,
        artist = artist,
        album = album,
        artworkUrl = artworkUrl,
        durationMs = durationMs,
        artistChannelId = artistChannelId,
        mediaUri = if (serverUrl.isBlank()) "" else "${serverUrl.trimEnd('/')}/api/stream/$id",
    )

    companion object {
        fun from(track: Track): HandoffTrack = HandoffTrack(
            id = track.id,
            title = track.title,
            artist = track.artist,
            album = track.album,
            artworkUrl = track.artworkUrl,
            durationMs = track.durationMs,
            artistChannelId = track.artistChannelId,
        )
    }
}

/**
 * Queue handoff between the phone and the watch over the Wear OS Data Layer.
 * The receiver plays the queue from [index] at [positionMs] (paused when
 * [playing] is false), so the two devices never fight over one speaker.
 */
@Serializable
data class HandoffPayload(
    /** "phone" or "watch" — the sender; the receiver ignores its own echo. */
    val from: String = "",
    /** Server the tracks belong to (the receiver rebuilds stream URLs). */
    val serverUrl: String = "",
    val tracks: List<HandoffTrack> = emptyList(),
    val index: Int = 0,
    val positionMs: Long = 0L,
    val playing: Boolean = true,
)
