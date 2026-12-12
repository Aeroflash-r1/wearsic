package com.wearsic.app.tile

/**
 * Latest playback identity for the Wear OS tile. Updated by the playback
 * ViewModel from its UI state; read by [WearsicTileService] on request.
 * Position ticks do NOT count as changes (the tile would refresh every
 * couple of seconds for nothing) — only track/play-state transitions do.
 */
object TilePlaybackStore {

    data class Snapshot(
        val title: String = "",
        val artist: String = "",
        val isPlaying: Boolean = false,
        val hasTrack: Boolean = false,
        val progressFraction: Float = 0f,
        val trackId: String = "",
        val artworkUrl: String? = null,
    )

    @Volatile
    private var current = Snapshot()

    fun snapshot(): Snapshot = current

    /** Returns true when identity/play state changed (refresh worth it). */
    fun update(
        title: String,
        artist: String,
        isPlaying: Boolean,
        hasTrack: Boolean,
        progressFraction: Float = 0f,
        trackId: String = "",
        artworkUrl: String? = null,
    ): Boolean {
        val previous = current
        val next = Snapshot(
            title = title.trim(),
            artist = artist.trim(),
            isPlaying = isPlaying,
            hasTrack = hasTrack,
            progressFraction = progressFraction.coerceIn(0f, 1f),
            trackId = trackId.trim(),
            artworkUrl = artworkUrl?.trim()?.takeIf { it.isNotEmpty() },
        )
        current = next
        return previous.hasTrack != next.hasTrack ||
            previous.title != next.title ||
            previous.artist != next.artist ||
            previous.isPlaying != next.isPlaying ||
            previous.trackId != next.trackId ||
            previous.artworkUrl != next.artworkUrl
    }

    /** Test hook: back to the idle snapshot. */
    fun reset() {
        current = Snapshot()
    }
}
