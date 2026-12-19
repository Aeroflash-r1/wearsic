package com.wearsic.server

/**
 * Everything the engine persists: account cookie settings, favorites,
 * playlists, loudness measurements, surrogate matches and the durable
 * stream-target/wall-throttle cache ([StreamTargetPersistence]).
 *
 * Implementations:
 *  - [JdbcDatabase]  — sqlite-jdbc, used by the Termux/Docker/Linux server.
 *
 * All implementations are expected to be thread-safe (the server calls
 * them from many coroutines via dbCall) and to enforce the same hard caps,
 * so behavior does not depend on the host.
 */
interface Database : StreamTargetPersistence {

    /** SQLite file path (":memory:" for tests). */
    val dbPath: String

    fun ping(): Boolean

    fun close()

    fun getSetting(key: String): String?

    fun setSetting(key: String, value: String)

    fun getMatchedVideoId(surrogateId: String, nowMs: Long = System.currentTimeMillis()): String?

    fun putMatchedVideoId(surrogateId: String, videoId: String, nowMs: Long = System.currentTimeMillis())

    fun matchCount(): Int

    fun clearStaleMatchesOnce(markerKey: String, markerValue: String)

    fun listFavorites(): List<TrackDto>

    fun addFavorite(track: TrackDto)

    fun removeFavorite(videoId: String)

    fun listPlaylists(): List<PlaylistSummaryDto>

    fun createPlaylist(name: String): PlaylistSummaryDto

    /** Renames a playlist; false when [playlistId] does not exist. */
    fun renamePlaylist(playlistId: String, name: String): Boolean

    /** Deletes a playlist and its track rows; false when it does not exist. */
    fun deletePlaylist(playlistId: String): Boolean

    fun getPlaylistTracks(playlistId: String): PlaylistTracksResponse?

    fun addTrackToPlaylist(playlistId: String, track: TrackDto)

    fun deletePlaylistTrack(playlistId: String, videoId: String)

    fun getLoudness(videoId: String): LoudnessEntry?

    fun putLoudness(videoId: String, entry: LoudnessEntry)

    companion object {
        /**
         * Compatibility factory: existing call sites (and tests) keep
         * writing `Database(path)` and get the JDBC backend. The phone app
         * constructs its own implementation instead.
         */
        operator fun invoke(dbPath: String): Database = JdbcDatabase(dbPath)
    }
}
