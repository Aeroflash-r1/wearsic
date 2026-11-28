package com.wearsic.server

/**
 * Abstraction over the music-metadata source used by /api/search. Exists so
 * the search orchestration can be unit-tested without network access.
 *
 * The production source is YouTube Music (InnerTube), which returns real
 * YouTube videoIds directly - no surrogate ids, no second matching step.
 */
interface MetadataSource {
    /** Search YouTube Music for songs matching [query]. Empty when nothing usable. */
    suspend fun searchSongs(query: String, limit: Int = 10): List<YtmTrack>

    /**
     * Search YouTube Music's VIDEO shelf (same InnerTube endpoint, no Songs
     * filter). This is the cheap rescue for exact-name misses: unreleased
     * uploads, leaks and rips that are absent from the music catalog but sit
     * in the same index. One ~0.5s round trip instead of the multi-second
     * NewPipe scrape the orchestrator used to pay for this.
     *
     * Default empty = "not supported" so test fakes stay trivial.
     */
    suspend fun searchVideos(query: String, limit: Int = 10): List<YtmTrack> = emptyList()

    /**
     * Recover one track's metadata by videoId. YTM ids are already playable
     * so the production source has nothing to recover (default null); kept
     * for interface symmetry and fakes.
     */
    suspend fun lookupTrack(videoId: String): YtmTrack? = null

    /** Convert a YTM track to the wire DTO (videoId is the real YouTube id). */
    fun toTrackDto(track: YtmTrack): TrackDto
}

/**
 * Abstraction over the YouTube extraction layer (NewPipeExtractor). Exists so
 * AudioProxy, the routes and tests can work against canned
 * results without any network access.
 */
interface YoutubeMetadataClient {
    /** YouTube search with the same dedup/caching semantics as production. */
    suspend fun search(query: String): List<TrackDto>

    /**
     * Same search with a page-size wish ( Show more ). Default keeps every
     * existing caller on first-page behavior.
     */
    suspend fun search(query: String, limit: Int): List<TrackDto> = search(query)

    /** Resolve a playable stream target for [videoId] (URL + MIME type). */
    suspend fun streamTarget(videoId: String): StreamTarget?

    /**
     * Resolve with control over the SLOW path.
     *
     * [allowExtraction] = false is the lean-only contract used by every
     * background warm-up (search results, album/playlist rows, radio): it may
     * return a cached or freshly-lean-resolved target, or null, but it must
     * never enter the NewPipe extractor. Background work that can enter the
     * extractor is background work a user tap then queues behind — the
     * single biggest tap-to-play latency bug this server had.
     *
     * Default delegates to [streamTarget] so fakes stay trivial.
     */
    suspend fun streamTarget(videoId: String, allowExtraction: Boolean): StreamTarget? =
        streamTarget(videoId)

    /**
     * GENERAL YouTube search (no music filter). Used to rescue exact-name
     * misses: uploads like unreleased audio/rips exist in YouTube's general
     * index but not in the music catalog, so the music-filtered search never
     * sees them. Default empty = "not supported".
     */
    suspend fun searchGeneral(query: String, limit: Int): List<TrackDto> = emptyList()

    /** Autocomplete suggestions for a prefix. */
    suspend fun suggestions(prefix: String): List<String>

    /** Songs related to [videoId] (radio), filtered to <=10-minute tracks. */
    suspend fun related(videoId: String): List<TrackDto> =
        relatedWithHints(videoId, artist = null, title = null)

    /**
     * Songs related to [videoId], with the seed's artist/title hints so the
     * server can rank same-artist candidates first and drop off-artist junk
     * when enough strong matches exist (queue/radio accuracy). Implementers
     * may override; the default falls back to plain [related].
     */
    suspend fun relatedWithHints(videoId: String, artist: String?, title: String?): List<TrackDto> =
        related(videoId)

    /** Album search (returns playlist URLs as ids, per the API contract). */
    suspend fun searchAlbums(query: String): List<AlbumDto>

    /** Tracks of a playlist/album URL (max 10, per the API contract). */
    suspend fun playlistByUrl(url: String): PlaylistTracksResponse?
}
