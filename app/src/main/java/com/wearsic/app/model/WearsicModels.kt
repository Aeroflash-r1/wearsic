package com.wearsic.app.model

data class Track(
    val id: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val artworkUrl: String? = null,
    val durationMs: Long = 0L,
    val mediaUri: String = "",
    val isFavorite: Boolean = false,
    /**
     * `UC…` channel id of [artist] when the source row linked it (server
     * proto field 9). Opening the artist then skips the server's
     * name-resolution search. Null for older rows / local-only tracks.
     */
    val artistChannelId: String? = null
)

data class Album(
    val id: String = "",
    val name: String = "",
    val uploader: String = "",
    val thumbnailUrl: String? = null
)

/**
 * YouTube Music account state as the watch sees it. Tokens/cookies never
 * cross the wire to the watch: only this summary does.
 */
data class AccountStatus(
    val hasCookie: Boolean = false,
    val connected: Boolean = false,
    val accountName: String? = null,
    /** Profile avatar fetched from the YouTube Music account menu. */
    val accountThumbnail: String? = null,
    val checkedAtMillis: Long = 0L,
    val error: String? = null,
)

/** One titled shelf of the signed-in YouTube Music home feed. */
data class AccountShelf(
    val title: String = "",
    val tracks: List<Track> = emptyList(),
)

/** A YouTube Music mix/playlist card from the account home feed. */
data class AccountMix(
    val id: String = "",
    val title: String = "",
    val subtitle: String? = null,
    val thumbnailUrl: String? = null,
)

/** A playlist from the connected YouTube Music library. */
data class AccountPlaylist(
    val id: String = "",
    val title: String = "",
    val subtitle: String? = null,
    val thumbnailUrl: String? = null,
)

/** An artist from the connected YouTube Music library. */
data class AccountArtist(
    val id: String = "",
    val name: String = "",
    val subtitle: String? = null,
    val thumbnailUrl: String? = null,
)

/** A real artist catalog: portrait + every song YouTube lists for them. */
data class AccountArtistDetail(
    val id: String = "",
    val name: String = "",
    val subtitle: String? = null,
    val thumbnailUrl: String? = null,
    val tracks: List<Track> = emptyList(),
    val albums: List<AccountMix> = emptyList(),
)

/** How lyrics are presented: timed lines, plain text, or nothing. */
enum class LyricsMode { Synced, Plain, Unavailable }

data class LyricLine(
    val timeMs: Long? = null,
    val text: String = "",
)

data class Lyrics(
    val mode: LyricsMode = LyricsMode.Unavailable,
    val source: String? = null,
    val lines: List<LyricLine> = emptyList(),
    val plainText: String? = null,
) {
    /**
     * Index of the line being sung at [positionMs], or -1 before the first
     * timed line (or for non-synced lyrics).
     */
    fun activeIndexFor(positionMs: Long): Int =
        if (mode == LyricsMode.Synced && lines.isNotEmpty()) {
            lines.indexOfLast { it.timeMs != null && it.timeMs <= positionMs }.coerceAtLeast(0)
        } else {
            -1
        }
}

/**
 * Sanity gate for synced timings, mirroring the server's LrcParser rule.
 * Some provider entries are auto-synced garbage (every line bunched into
 * the first quarter of the track): highlighting from them puts lines
 * ~20s ahead of the audio ("completely out of sync"). Good entries span
 * the track with ~2-3s median gaps. Fewer than 8 timed lines can't be
 * judged and pass.
 */
internal fun isPlausibleSyncedLines(lines: List<LyricLine>, durationMs: Long): Boolean {
    val times = lines.mapNotNull { it.timeMs }.sorted()
    if (times.size < 8) return true
    if (durationMs > 0 && times.last() < durationMs * 40 / 100) return false
    val gaps = times.zipWithNext { a, b -> b - a }
    val medianGap = gaps.sorted()[gaps.size / 2]
    val denseFraction = gaps.count { it < 600L }.toDouble() / gaps.size
    return !(medianGap < 600L && denseFraction > 0.5)
}

/**
 * Downgrades implausible synced lyrics to plain (untimed) display: the
 * words stay readable in order, but nothing karaoke-highlights at wrong
 * times. Applied to fresh fetches AND cached Room rows (a bad entry
 * cached by an older build must not resurrect its wrong timings).
 */
internal fun Lyrics.withPlausibleSync(durationMs: Long): Lyrics {
    if (mode != LyricsMode.Synced) return this
    if (isPlausibleSyncedLines(lines, durationMs)) return this
    return copy(
        mode = LyricsMode.Plain,
        lines = lines.map { it.copy(timeMs = null) },
        plainText = plainText ?: lines.joinToString("\n") { it.text },
    )
}

data class Playlist(
    val id: String = "",
    val name: String = "",
    val trackCount: Int = 0,
    val thumbnailUrl: String? = null,
    /** Display subtitle when known (YouTube Music account playlists). */
    val subtitle: String? = null
)

data class PlaybackUiState(
    val currentTrack: Track = Track(),
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val currentPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackError: String? = null,
    val outputDeviceName: String = "Watch Speaker",
    val isBluetoothConnected: Boolean = false,
    val hasNext: Boolean = false,
    val hasPrevious: Boolean = false,
    val playlist: List<Track> = emptyList(),
    val currentTrackIndex: Int = 0,
    val shuffleEnabled: Boolean = false,
    val repeatMode: Int = 0
) {
    /**
     * True when two consecutive states differ ONLY in [currentPositionMs].
     *
     * The controller re-emits every 2 s while playing to advance the progress
     * ring. Every one of those emissions woke the ViewModel-level collectors
     * (which read from a scope that outlives the screen), so with nothing on
     * screen — watch dark, music playing, the common case — the process still
     * woke twice a second for state that only a visible ring reads.
     *
     * Collectors that do NOT need position use
     * `distinctUntilChanged { old, next -> old.sameExceptPosition(next) }`
     * and then only fire on a real change: a new track, play/pause, a queue
     * edit. The Player screen keeps the full flow, so its ring is unaffected.
     */
    fun sameExceptPosition(other: PlaybackUiState): Boolean =
        currentTrack == other.currentTrack &&
            isPlaying == other.isPlaying &&
            isBuffering == other.isBuffering &&
            durationMs == other.durationMs &&
            playbackError == other.playbackError &&
            outputDeviceName == other.outputDeviceName &&
            isBluetoothConnected == other.isBluetoothConnected &&
            hasNext == other.hasNext &&
            hasPrevious == other.hasPrevious &&
            playlist == other.playlist &&
            currentTrackIndex == other.currentTrackIndex &&
            shuffleEnabled == other.shuffleEnabled &&
            repeatMode == other.repeatMode
}
