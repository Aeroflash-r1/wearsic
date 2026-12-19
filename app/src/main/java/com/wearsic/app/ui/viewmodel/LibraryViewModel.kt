package com.wearsic.app.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wearsic.app.WearsicApp
import com.wearsic.app.data.FailoverState
import com.wearsic.app.model.Album
import com.wearsic.app.model.ArtistGroup
import com.wearsic.app.model.DnsError
import com.wearsic.app.model.HostUnreachableError
import com.wearsic.app.model.NetworkError
import com.wearsic.app.model.Playlist
import com.wearsic.app.model.TimeoutError
import com.wearsic.app.model.Track
import com.wearsic.app.model.displayMessage
import com.wearsic.app.model.isOfflineFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ViewModel responsible for library content: favorites, playlists, albums, artists.
 * Handles all library browsing and discovery operations.
 */
class LibraryViewModel(application: Application) : AndroidViewModel(application) {

    private companion object {
        /** Network failures flip the UI offline only after this much silence. */
        const val OFFLINE_GRACE_MS = 30_000L
    }

    /**
     * Share the process-wide graph that WearsicApp's warm-up thread already
     * built. Constructing fresh repositories here would redo that work on the
     * main thread and leave the app with two sets of clients/repositories
     * (the warm-up's copies went unused). The fallback keeps plain-Application
     * hosts — unit tests — working.
     */
    private val container = (application as? WearsicApp)?.container
        ?: com.wearsic.app.di.AppContainer.shared(application)
    private val musicRepository = container.musicRepository
    private val recentRepository = container.recentRepository
    private val favoriteRepository = container.favoriteRepository

    /** Live search-suggestions preference (set from Settings). */
    private val _searchSuggestionsEnabled = MutableStateFlow(true)
    val searchSuggestionsEnabled: StateFlow<Boolean> = _searchSuggestionsEnabled.asStateFlow()

    init {
        // Always keep the toggle mirrored — not a WhileSubscribed stateIn:
        // onSearchTextChanged reads .value, and if nothing happened to be
        // subscribed to the flow at that moment, a lazy stateIn would still
        // report the default (true) and the disabled toggle would never
        // actually disable suggestions.
        viewModelScope.launch {
            container.preferencesRepository.searchSuggestionsEnabledFlow.collect {
                _searchSuggestionsEnabled.value = it
            }
        }
    }

    val recentTracks: StateFlow<List<Track>> = recentRepository.recentTracksFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * MOST PLAYED — the same Room table the recents shelf reads, ranked by
     * cumulative play count (kept since the v1.9.49 redesign; every play
     * bumps the row). Powers the "Most played" shelf on Home without any
     * new table, migration beyond the playCount column, or server call.
     */
    val mostPlayedTracks: StateFlow<List<Track>> = recentRepository.mostPlayedFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * Tears down this manually-constructed ViewModel's scope when the owning
     * player ViewModel is cleared (the framework never calls onCleared here).
     */
    fun release() {
        viewModelScope.cancel()
    }

    // ============================================================================
    // Server reachability (drives the offline surface)
    // ============================================================================

    /**
     * True while the server is considered up. HYSTERESIS on purpose: watch
     * Wi-Fi power-save makes single round-trips time out all the time, so a
     * one-miss "offline→online→offline" flip-flop (what v1.9.41 did) is
     * exactly the inconsistent state the user sees on the home screen:
     *
     *   · a SUCCESS flips to online IMMEDIATELY;
     *   · a network-shaped FAILURE only flips to offline when the last
     *     success is older than [OFFLINE_GRACE_MS] (30 s) — transient blips
     *     are invisible, a genuinely down server shows within half a minute.
     */
    private val _serverReachable = MutableStateFlow(true)
    val serverReachable: StateFlow<Boolean> = _serverReachable.asStateFlow()

    /**
     * Name of the server profile the failover coordinator switched to, while
     * its "switched" banner should be visible; null otherwise. Read straight
     * from the process-wide coordinator so a manual profile change in
     * Settings and an automatic one can never disagree about the banner.
     */
    val failoverServerName: StateFlow<String?> = container.serverFailover.state
        .map { (it as? FailoverState.Switched)?.profileName }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Quick live health probe used by the idle offline monitor. */
    suspend fun isServerHealthy(): Boolean =
        musicRepository.probeServerHealth(musicRepository.serverUrlFlow.first()).isSuccess

    /** A network failure marks offline only after this long without success. */
    private var lastServerSuccessAt = 0L
    private var everSucceeded = false

    /** One health-confirmation ping at a time (a search burst must not spam). */
    private val confirmPingGate = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Launch gate for opportunistic LAN-preference checks (see below). */
    private var lastLanPreferenceLaunchAt = 0L

    private fun reportServerResult(result: Result<*>) {
        val e = result.exceptionOrNull()
        if (e == null || !isNetworkFailure(e)) {
            lastServerSuccessAt = System.currentTimeMillis()
            everSucceeded = true
            if (!_serverReachable.value) _serverReachable.value = true
            // Let the failover coordinator see successes too: they clear its
            // "no alternative" state, and age out the switched banner.
            container.serverFailover.onServerReachable()
            // Opportunistic LAN preference: healthy-but-slow cloud is
            // "reachable" forever, so without this the watch hairpins
            // through the tunnel while sitting next to its LAN server.
            // The coordinator debounces hard (10 min); this launch gate
            // just keeps success bursts from spawning coroutines at all.
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastLanPreferenceLaunchAt > 60_000L) {
                lastLanPreferenceLaunchAt = nowMs
                viewModelScope.launch { container.serverFailover.maybePreferLan() }
            }
            return
        }
        val stale = everSucceeded &&
            (System.currentTimeMillis() - lastServerSuccessAt) > OFFLINE_GRACE_MS
        if (stale && _serverReachable.value && confirmPingGate.compareAndSet(false, true)) {
            // One slow failure alone proves nothing: a search may legitimately
            // run long on a HEALTHY server. Before the UI announces offline,
            // confirm with a quick health ping; if it answers (or fails with
            // anything network-plausible-but-alive), the server stays online.
            viewModelScope.launch {
                try {
                    val ping = musicRepository.probeServerHealth(
                        musicRepository.serverUrlFlow.first()
                    )
                    val pingError = ping.exceptionOrNull()
                    if (pingError != null && isNetworkFailure(pingError)) {
                        _serverReachable.value = false
                        // Offline is now CONFIRMED (hysteresis + health ping
                        // both agree) — this is the failover trigger. Launch,
                        // never block: the banner must appear on time even
                        // while the probe round runs for a few seconds.
                        viewModelScope.launch {
                            container.serverFailover.onServerUnreachable()
                        }
                    } else {
                        // Reachable after all — refresh the success clock so
                        // the next miss starts its grace window fresh.
                        lastServerSuccessAt = System.currentTimeMillis()
                    }
                } catch (_: Exception) {
                    // Probe transport hiccup — keep the current online state.
                } finally {
                    confirmPingGate.set(false)
                }
            }
        }
    }

    private fun isNetworkFailure(e: Throwable): Boolean = when (e) {
        is TimeoutError, is HostUnreachableError, is DnsError, is NetworkError -> true
        else -> false
    }

    // ============================================================================
    // Favorites State
    // ============================================================================

    data class FavoritesUiState(
        val tracks: List<Track> = emptyList(),
        val isLoading: Boolean = false,
        val errorMessage: String? = null
    )

    private val _favoritesState = MutableStateFlow(FavoritesUiState())
    val favoritesState: StateFlow<FavoritesUiState> = _favoritesState.asStateFlow()

    /** Live local favorite ids for hearts everywhere (Room-backed, offline-safe). */
    val favoriteIds: StateFlow<Set<String>> = favoriteRepository.favoriteIdsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    init {
        // The Favorites UI is fed straight from the local Room store — instant,
        // offline-safe, no network round trip. Server import happens separately
        // via refreshFavorites() and never gates what the screen shows.
        viewModelScope.launch {
            favoriteRepository.favoriteTracksFlow.collect { tracks ->
                _favoritesState.value = FavoritesUiState(
                    tracks = tracks,
                    isLoading = false,
                    errorMessage = null,
                )
                prewarmFavorites(tracks)
            }
        }
    }

    /** Favorites already warmed in this process (avoids re-resolving on refresh). */
    private val prewarmedFavoriteIds = mutableSetOf<String>()

    /**
     * Resolve the top favorites as soon as the list loads, so tapping one
     * starts playback from a cached target instead of a cold extraction.
     * Capped at three and de-duplicated per process.
     */
    private fun prewarmFavorites(tracks: List<Track>) {
        val ids = tracks.asSequence()
            .map { it.id }
            .filter { it.isNotBlank() && it !in prewarmedFavoriteIds }
            .distinct()
            .take(3)
            .toList()
        if (ids.isEmpty()) return
        prewarmedFavoriteIds.addAll(ids)
        viewModelScope.launch(Dispatchers.IO) {
            musicRepository.prewarmTracks(ids)
        }
    }

    fun refreshFavorites() {
        // Favorites are local and always current; "refresh" only attempts a
        // best-effort merge of the server backup (never blocks, never wipes).
        viewModelScope.launch {
            favoriteRepository.importFromServer()
        }
    }

    /** Local toggle (instant). Server backup push is fire-and-forget. */
    fun toggleFavorite(track: Track) {
        viewModelScope.launch {
            if (track.id in favoriteIds.value) {
                favoriteRepository.removeFavorite(track.id)
            } else {
                favoriteRepository.addFavorite(track)
            }
        }
    }

    /** Explicit write used when the heart's truth is the union of local
     *  favorites and YouTube likes: toggle would flip the wrong way for a
     *  song that is only liked on YouTube. */
    fun setFavorite(track: Track, favorite: Boolean) {
        viewModelScope.launch {
            if (favorite) favoriteRepository.addFavorite(track)
            else favoriteRepository.removeFavorite(track.id)
        }
    }

    fun removeFavorite(trackId: String) {
        viewModelScope.launch {
            favoriteRepository.removeFavorite(trackId)
        }
    }

    // ============================================================================
    // Playlists State
    // ============================================================================

    data class PlaylistsUiState(
        val favorites: List<Track> = emptyList(),
        val playlists: List<Playlist> = emptyList(),
        val isLoading: Boolean = false,
        val errorMessage: String? = null
    )

    private val _playlistsState = MutableStateFlow(PlaylistsUiState())
    val playlistsState: StateFlow<PlaylistsUiState> = _playlistsState.asStateFlow()

    fun refreshLibrary() {
        if (_playlistsState.value.isLoading) return
        _playlistsState.update { it.copy(isLoading = true, errorMessage = null) }
        viewModelScope.launch {
            // Favorites are local — they are already current; only a
            // best-effort server-backup merge is attempted.
            favoriteRepository.importFromServer()
            val favorites = _favoritesState.value.tracks

            val playlistsResult = musicRepository.getPlaylists()
            reportServerResult(playlistsResult)

            var errorMessage: String? = null
            val localPlaylists = playlistsResult.getOrNull()
            if (localPlaylists == null) {
                errorMessage = playlistsResult.exceptionOrNull()?.displayMessage("Could not load playlists")
            }
            // Merge YouTube Music account playlists into the same rows as
            // local Wearsic playlists (best-effort: no cookie / offline
            // simply adds none). Account rows carry the server-resolved
            // "account-playlist:<id>" ref and open through the same detail
            // screen; long-press delete stays local-only (see Playlists).
            val accountPlaylists = if (localPlaylists != null) {
                musicRepository.getAccountPlaylists(limit = 25).getOrNull().orEmpty()
            } else {
                emptyList()
            }
            val playlists = localPlaylists?.let { local ->
                (local + accountPlaylists.map { account ->
                    Playlist(
                        id = "account-playlist:${account.id}",
                        name = account.title,
                        thumbnailUrl = account.thumbnailUrl,
                        subtitle = account.subtitle,
                    )
                }).distinctBy { it.id }
            }

            _playlistsState.update {
                it.copy(
                    favorites = favorites,
                    playlists = playlists ?: it.playlists,
                    isLoading = false,
                    errorMessage = errorMessage
                )
            }
        }
    }

    // ============================================================================
    // AI Playlist Creation
    // ============================================================================

    data class AiCreateUiState(
        val isLoading: Boolean = false,
        val errorMessage: String? = null,
        val aiUsed: Boolean = false,
        val createdName: String? = null,
    )

    private val _aiCreateState = MutableStateFlow(AiCreateUiState())
    val aiCreateState: StateFlow<AiCreateUiState> = _aiCreateState.asStateFlow()

    /**
     * Create a playlist server-side with the AI re-ranker (when configured):
     * 15 tracks seeded from the user's favorites/recents, genre hint
     * included. Refreshes the playlist list on success.
     */
    fun createAiPlaylist(name: String, genre: String?) {
        if (_aiCreateState.value.isLoading) return
        viewModelScope.launch {
            _aiCreateState.update {
                it.copy(isLoading = true, errorMessage = null, createdName = null)
            }
            // Favorites are the strongest taste signal, recents fill the gaps.
            // An empty history is still a valid request: a selected vibe (or
            // the server's broad catalog fallback) can create a first playlist.
            val tasteTracks = (_favoritesState.value.tracks + recentTracks.value)
                .distinctBy { it.id }
                .filter { it.id.isNotBlank() }
            val seeds = tasteTracks.take(6).map { it.id }
            val artists = tasteTracks.groupBy { it.artist.trim().lowercase() }
                .entries.sortedByDescending { it.value.size }
                .take(5)
                .map { it.value.first().artist.trim() }
                .filter { it.isNotEmpty() }
            val genres = listOfNotNull(genre?.trim()?.lowercase()?.takeIf { it.isNotEmpty() })
            musicRepository.createAiPlaylist(
                name = name,
                genres = genres,
                seedTrackIds = seeds,
                topArtists = artists,
                limit = 15,
            ).onSuccess { resp ->
                _aiCreateState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = null,
                        aiUsed = resp.aiUsed,
                        createdName = resp.name,
                    )
                }
                refreshLibrary()
            }.onFailure { err ->
                _aiCreateState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = err.displayMessage("Could not create AI playlist"),
                    )
                }
            }
        }
    }

    fun clearAiCreateResult() {
        _aiCreateState.value = AiCreateUiState()
    }

    // ============================================================================
    // Playlist Detail State
    // ============================================================================

    data class PlaylistDetailUiState(
        val playlistId: String = "",
        val tracks: List<Track> = emptyList(),
        val isLoading: Boolean = false,
        val errorMessage: String? = null
    )

    private val _playlistDetailState = MutableStateFlow(PlaylistDetailUiState())
    val playlistDetailState: StateFlow<PlaylistDetailUiState> = _playlistDetailState.asStateFlow()

    private var detailJob: Job? = null

    // Playlist id -> tracks. An album opened from an artist used to re-hit
    // YouTube every single time it was re-opened; this makes a repeat open
    // instant. Cleared per playlist whenever its contents change.
    private val playlistTrackCache = mutableMapOf<String, List<Track>>()

    fun loadPlaylistTracks(playlistId: String, forceRefresh: Boolean = false) {
        val current = _playlistDetailState.value
        if (current.playlistId == playlistId && (current.isLoading || current.errorMessage == null)) return

        if (!forceRefresh) {
            val cached = playlistTrackCache[playlistId]
            if (cached != null) {
                detailJob?.cancel()
                _playlistDetailState.value = PlaylistDetailUiState(
                    playlistId = playlistId,
                    tracks = cached,
                    isLoading = false
                )
                return
            }
        } else {
            playlistTrackCache.remove(playlistId)
        }

        detailJob?.cancel()
        detailJob = viewModelScope.launch {
            _playlistDetailState.update {
                it.copy(playlistId = playlistId, isLoading = true, errorMessage = null, tracks = emptyList())
            }
            var result = musicRepository.getPlaylistTracksFlexible(playlistId)
            if (result.isFailure) {
                // Albums/playlists can take a while to resolve on the server
                // (a full YouTube album fetch). Retry after a real delay, not
                // 1.5 s — a premature retry just hits the same cold state.
                delay(8000)
                result = musicRepository.getPlaylistTracksFlexible(playlistId)
            }
            result.onSuccess { tracks ->
                if (_playlistDetailState.value.playlistId != playlistId) return@onSuccess
                playlistTrackCache[playlistId] = tracks
                _playlistDetailState.update {
                    it.copy(playlistId = playlistId, tracks = tracks, isLoading = false, errorMessage = null)
                }
            }.onFailure { err ->
                if (_playlistDetailState.value.playlistId != playlistId) return@launch
                _playlistDetailState.update {
                    it.copy(playlistId = playlistId, isLoading = false, errorMessage = err.displayMessage("Could not load playlist"))
                }
            }
        }
    }

    fun removeTrackFromPlaylist(playlistId: String, trackId: String) {
        viewModelScope.launch {
            val result = musicRepository.removeTrackFromPlaylist(playlistId, trackId)
            result.onSuccess {
                playlistTrackCache.remove(playlistId)
                _playlistDetailState.update { current ->
                    current.copy(
                        tracks = current.tracks.filterNot { it.id == trackId },
                        errorMessage = null
                    )
                }
                refreshLibrary()
            }.onFailure { err ->
                _playlistDetailState.update {
                    it.copy(errorMessage = err.displayMessage("Could not remove track"))
                }
            }
        }
    }

    fun removePlaylist(id: String) {
        viewModelScope.launch {
            musicRepository.removeTrackFromPlaylist(id, "*")
            refreshLibrary()
        }
    }

    // ============================================================================
    // Playlist Creation
    // ============================================================================

    fun createPlaylist(name: String) {
        viewModelScope.launch {
            val created = musicRepository.createPlaylist(name.trim())
            created.onSuccess { playlist ->
                refreshLibrary()
            }
        }
    }

    fun createPlaylistAndAdd(name: String, track: Track?) {
        viewModelScope.launch {
            val created = musicRepository.createPlaylist(name.trim())
            created.onSuccess { playlist ->
                if (track != null && track.id.isNotBlank() && playlist.id.isNotBlank()) {
                    // playlist.id must be real: a decode fallback used to hand
                    // back an empty-id playlist, so this add hit a malformed
                    // /api/playlists//tracks URL and silently achieved
                    // nothing while the UI moved on as if it had worked. (The
                    // client now fails loudly; the guard is belt-and-braces.)
                    musicRepository.addTrackToPlaylist(playlist.id, track)
                }
                refreshLibrary()
            }
        }
    }

    fun addToPlaylist(playlistId: String, track: Track) {
        viewModelScope.launch {
            musicRepository.addTrackToPlaylist(playlistId, track)
            // The playlist now has a new row: don't serve the old cache.
            playlistTrackCache.remove(playlistId)
        }
    }

    // ============================================================================
    // Albums State
    // ============================================================================

    data class AlbumsUiState(
        val query: String = "",
        val albums: List<Album> = emptyList(),
        val isLoading: Boolean = false,
        val errorMessage: String? = null,
        /** Personalized "Albums for you" — seeded from top favorite artists. */
        val recommendedAlbums: List<Album> = emptyList(),
        val recommendedLoading: Boolean = false,
    )

    private val _albumsState = MutableStateFlow(AlbumsUiState())
    val albumsState: StateFlow<AlbumsUiState> = _albumsState.asStateFlow()

    private var albumsJob: Job? = null

    /**
     * Resolves the album for [track] (the player disc's "open the album"
     * tap) and reports it via [onResult].
     *
     * The server's precise two-step lookup is tried first; when it cannot
     * pin an album (or the server is unreachable), fall back to searching
     * the album catalog with the best query available — the track's real
     * album name when present, else title + artist — and take the top
     * match. Null means "no album could be found"; we never fabricate one.
     *
     * The result is CACHED per track id and PRE-WARMED as a track starts
     * (see [prewarmAlbum]) — a disc tap then answers instantly instead of
     * waiting a server round-trip. Misses are cached too, so a track that
     * has no album does not retry forever.
     *
     * ConcurrentHashMap REJECTS null values — caching a miss as a bare
     * null crashed the app (13 recorded release NPEs on 1.9.42, all
     * ConcurrentHashMap.putVal, right after a track started playing).
     * Misses are wrapped in Optional.empty() instead.
     */
    private val albumByTrackId =
        java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<Album>>()
    private val albumInFlight = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )
    private val albumWaiters = java.util.concurrent.ConcurrentHashMap<String, MutableList<(Album?) -> Unit>>()

    private fun cachedAlbum(id: String): Album? = albumByTrackId[id]?.orElse(null)

    private fun cacheAlbum(id: String, album: Album?) {
        albumByTrackId[id] =
            if (album == null) java.util.Optional.empty() else java.util.Optional.of(album)
    }

    /** Warm the disc-tap resolution in the background as a track starts. */
    fun prewarmAlbum(track: Track) {
        startAlbumResolve(track) { /* result lands in the cache */ }
    }

    fun openAlbumForTrack(track: Track, onResult: (Album?) -> Unit) {
        if (track.id.isBlank()) {
            onResult(null)
            return
        }
        if (albumByTrackId.containsKey(track.id)) {
            onResult(cachedAlbum(track.id))
            return
        }
        val waiters = albumWaiters.getOrPut(track.id) { java.util.concurrent.CopyOnWriteArrayList() }
        // Completed while this waiter was being attached?
        if (albumByTrackId.containsKey(track.id)) {
            waiters.remove(onResult)
            onResult(cachedAlbum(track.id))
            return
        }
        if (waiters.size < 4) waiters.add(onResult)
        startAlbumResolve(track) { album ->
            // Answers every pending tap exactly once; no cache hit = false.
            albumWaiters.remove(track.id)?.forEach { w -> w(album) }
        }
    }

    private fun startAlbumResolve(track: Track, onDone: (Album?) -> Unit) {
        val id = track.id
        if (id.isBlank()) {
            onDone(null)
            return
        }
        if (albumByTrackId.containsKey(id)) {
            onDone(cachedAlbum(id))
            return
        }
        if (!albumInFlight.add(id)) return // already resolving; waiters catch the result
        viewModelScope.launch {
            var album: Album? = null
            musicRepository.resolveTrackAlbum(track).onSuccess { album = it }
            if (album == null) {
                val albumLooksReal = track.album.isNotBlank() &&
                    track.album != "Single" &&
                    track.album.trim().lowercase() != track.title.trim().lowercase()
                val query = when {
                    albumLooksReal -> track.album
                    track.title.isNotBlank() && track.artist.isNotBlank() -> "${track.title} ${track.artist}"
                    track.title.isNotBlank() -> track.title
                    else -> ""
                }
                if (query.isNotBlank()) {
                    musicRepository.searchAlbums(query).onSuccess { albums ->
                        // Mirror the server's rule: never open a same-named
                        // album by a different artist. Only an uploader that
                        // equals the artist (normalized) or contains every
                        // artist token qualifies; otherwise nothing opens.
                        fun norm(s: String) =
                            s.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
                        val artistNorm = norm(track.artist)
                        val artistTokens = artistNorm.split(' ').filter { it.isNotEmpty() }
                        album = if (artistTokens.isEmpty()) {
                            null
                        } else {
                            albums.firstOrNull { a ->
                                val uploader = norm(a.uploader)
                                uploader == artistNorm || artistTokens.all { it in uploader }
                            }
                        }
                    }
                }
            }
            cacheAlbum(id, album)
            albumInFlight.remove(id)
            onDone(album)
        }
    }

    /**
     * Personalized album suggestions: resolve the user's top artists (from
     * favorites, then recents) as album searches and merge distinct results.
     * Purely additive — failures/silence never block the Albums screen.
     */
    fun refreshRecommendedAlbums() {
        if (_albumsState.value.recommendedLoading) return
        _albumsState.update { it.copy(recommendedLoading = true) }
        viewModelScope.launch {
            val favs = _favoritesState.value.tracks
            val artists = when {
                favs.isNotEmpty() -> favs.groupBy { it.artist.trim() }
                    .entries.sortedByDescending { it.value.size }.take(3).map { it.key }
                else -> recentTracks.value.map { it.artist.trim() }.filter { it.isNotEmpty() }.distinct().take(3)
            }
            if (artists.isEmpty()) {
                _albumsState.update { it.copy(recommendedLoading = false) }
                return@launch
            }
            val seen = HashSet<String>()
            val out = mutableListOf<Album>()
            for (artist in artists) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                musicRepository.searchAlbums(artist).onSuccess { albums ->
                    for (a in albums) {
                        if (seen.add(a.id)) out.add(a)
                        if (out.size >= 20) break
                    }
                }
            }
            _albumsState.update { it.copy(recommendedAlbums = out, recommendedLoading = false) }
        }
    }

    fun searchAlbums(query: String) {
        if (query.isBlank()) {
            _albumsState.update { it.copy(query = "", albums = emptyList(), isLoading = false) }
            return
        }
        albumsJob?.cancel()
        _albumsState.update { it.copy(query = query, isLoading = true, errorMessage = null) }
        albumsJob = viewModelScope.launch {
            val result = musicRepository.searchAlbums(query.trim())
            reportServerResult(result)
            result.onSuccess { albums ->
                _albumsState.update { it.copy(albums = albums, isLoading = false) }
            }.onFailure { err ->
                _albumsState.update {
                    it.copy(albums = emptyList(), isLoading = false, errorMessage = err.displayMessage("Could not load albums"))
                }
            }
        }
    }

    // ============================================================================
    // Artists State
    // ============================================================================

    data class ArtistsUiState(
        val artists: List<ArtistGroup> = emptyList(),
        val isLoading: Boolean = false
    )

    private val _artistsState = MutableStateFlow(ArtistsUiState())
    val artistsState: StateFlow<ArtistsUiState> = _artistsState.asStateFlow()

    fun refreshArtists() {
        viewModelScope.launch {
            _artistsState.value = ArtistsUiState(isLoading = true)
            // Fully local: the artists list is derived from favorites, recents
            // and downloads — all Room-backed, so it works offline and never
            // needs a server call.
            val favorites = _favoritesState.value.tracks
            val recents = recentTracks.value
            val downloads = withContext(Dispatchers.IO) {
                container.downloadRepository.completedTracksFlow.first()
            }
            val combined = (favorites + recents + downloads).distinctBy { it.id }
            val groups = combined
                .filter { it.artist.isNotBlank() }
                .groupBy { it.artist.trim().lowercase() }
                .map { (_, songs) ->
                    val sorted = songs.sortedBy { it.title.lowercase() }
                    ArtistGroup(
                        name = songs.first().artist.trim(),
                        songs = sorted,
                        channelId = sorted.firstNotNullOfOrNull {
                            it.artistChannelId?.takeIf { id -> id.startsWith("UC") }
                        }
                    )
                }
                .sortedBy { it.name.lowercase() }
            _artistsState.value = ArtistsUiState(artists = groups)
        }
    }

    // ============================================================================
    // Recommendations State ("Made for you" — Tier A+B)
    // ============================================================================

    data class RecommendationsUiState(
        val tracks: List<Track> = emptyList(),
        val isLoading: Boolean = false,
        val errorMessage: String? = null
    )

    private val _recommendationsState = MutableStateFlow(RecommendationsUiState())
    val recommendationsState: StateFlow<RecommendationsUiState> = _recommendationsState.asStateFlow()

    /** Incremented on every manual "Made for you" refresh. */
    private var _recommendationsRefreshNonce = 0

    /**
     * Every track id this session has already shown in "Made for you". A
     * refresh excludes them, so pressing refresh cannot hand back the same
     * list (the engine's candidate pool is finite and its ranking stable).
     */
    private val recommendationsShown = mutableSetOf<String>()

    /**
     * Load "Made for you" only when there is nothing to show. Opening the
     * screen used to force a full rebuild every time, which read as endless
     * loading for the same list; the explicit refresh button still forces one.
     */
    fun ensureRecommendations() {
        if (_recommendationsState.value.tracks.isNotEmpty()) return
        refreshRecommendations()
    }

    /**
     * Heuristic genre/vibe hints from listening history. Used to bias both
     * the recommendations and AI playlist builds — never the sole signal.
     */
    private fun listeningGenres(): List<String> {
        val pool = (_favoritesState.value.tracks + recentTracks.value).map { (it.title + " " + it.artist).lowercase() }
        if (pool.isEmpty()) return emptyList()
        val hints = mutableListOf<String>()
        // weighted keyword scoring over titles/artists
        val weights = mapOf(
            "chill" to listOf("lofi", "lo-fi", "chill", "calm", "smooth", "acoustic", "ambient", "sleep"),
            "focus" to listOf("focus", "study", "instrumental", "ambient", "deep focus"),
            "workout" to listOf("workout", "gym", "cardio", "energetic", "beats", "training", "bass"),
            "party" to listOf("party", "dance", "club", "remix", "festival", "hype"),
            "jazz" to listOf("jazz", "soul", "blues", "funk", "r&b", "rnb"),
            "throwback" to listOf("throwback", "hits", "classics", "90s", "80s", "oldschool"),
            "sad" to listOf("sad", "heartbreak", "emotional", "melancholy", "cry", "slow"),
            "love" to listOf("love", "romantic", "romance", "ballad"),
        )
        for ((hint, words) in weights) {
            val score = pool.count { text -> words.any { text.contains(it) } }
            if (score >= 2) hints.add(hint)
        }
        // Always include a couple of neutral defaults so an empty hint list
        // never disables the engine's genre-agnostic ranking.
        if (hints.size < 2) hints.addAll(listOf("chill", "focus"))
        return hints.distinct().take(5)
    }

    /**
     * Builds the seed input from LOCAL state — favorites first (the taste
     * profile), recents as a fallback when nothing is favorited yet — then
     * asks the server for merged, taste-ranked recommendations. One round
     * trip; results are cached server-side for 30 minutes.
     */
    fun refreshRecommendations() {
        if (_recommendationsState.value.isLoading) return
        // Each manual refresh rotates the server's seed pool so "Made for
        // this moment" surfaces DIFFERENT songs every time.
        _recommendationsRefreshNonce++
        viewModelScope.launch {
            _recommendationsState.update { it.copy(isLoading = true, errorMessage = null) }
            val favs = _favoritesState.value.tracks
            val seeds = when {
                favs.isNotEmpty() -> favs.take(6).map { it.id }
                else -> recentTracks.value.take(6).map { it.id }
            }
            if (seeds.isEmpty()) {
                _recommendationsState.value = RecommendationsUiState(
                    errorMessage = "Favorite or play a few songs first"
                )
                return@launch
            }
            // Taste profile: the top artists among favorites become the boost
            // set the server scores candidates against.
            val artists = favs.groupBy { it.artist.trim().lowercase() }
                .entries
                .sortedByDescending { it.value.size }
                .take(5)
                .map { it.value.first().artist.trim() }
            // Exclude what this session already showed: without it a refresh
            // rebuilt the same ranked list from the same finite pool.
            val exclude = (favs.map { it.id } + recommendationsShown).distinct()
            val genres = listeningGenres()
            val result = musicRepository.getRecommendations(
                seeds, artists, exclude, refreshNonce = _recommendationsRefreshNonce, genres = genres
            )
            result.onSuccess { tracks ->
                recommendationsShown += tracks.map { it.id }
                _recommendationsState.value = RecommendationsUiState(tracks = tracks)
            }.onFailure { err ->
                _recommendationsState.value = RecommendationsUiState(
                    errorMessage = err.displayMessage("Could not load recommendations")
                )
            }
        }
    }

    /**
     * "Show more" on Mix: fetch another batch of taste-ranked tracks that are
     * NOT already in the list, then APPEND so the previous songs stay. The
     * server has no offset, so excluding the loaded ids yields fresh picks.
     */
    fun loadMoreRecommendations() {
        val current = _recommendationsState.value
        if (current.isLoading) return
        viewModelScope.launch {
            _recommendationsState.update { it.copy(isLoading = true) }
            val favs = _favoritesState.value.tracks
            val seeds = when {
                favs.isNotEmpty() -> favs.take(6).map { it.id }
                else -> recentTracks.value.take(6).map { it.id }
            }
            if (seeds.isEmpty()) {
                _recommendationsState.update { it.copy(isLoading = false) }
                return@launch
            }
            val artists = favs.groupBy { it.artist.trim().lowercase() }
                .entries.sortedByDescending { it.value.size }.take(5)
                .map { it.value.first().artist.trim() }
            // Exclude favorites AND everything already shown: the engine's
            // candidate pool is finite, so asking for a bigger top-N returned
            // the SAME songs and "Show more" appended nothing. Excluding the
            // loaded ids makes the server hand back the NEXT unseen picks.
            val exclude = (favs.map { it.id } + current.tracks.map { it.id } + recommendationsShown).distinct()
            val result = musicRepository.getRecommendations(
                seeds, artists, exclude, limit = 25, genres = listeningGenres()
            )
            result.onSuccess { more ->
                val fresh = more.filterNot { t -> current.tracks.any { it.id == t.id } }
                recommendationsShown += fresh.map { it.id }
                _recommendationsState.update {
                    it.copy(tracks = it.tracks + fresh, isLoading = false, errorMessage = null)
                }
            }.onFailure {
                _recommendationsState.update { it.copy(isLoading = false) }
            }
        }
    }

    // ============================================================================
    // Search State
    // ============================================================================

    data class SearchUiState(
        val query: String = "",
        val results: List<Track> = emptyList(),
        val isSearching: Boolean = false,
        val errorMessage: String? = null,
        /** True when the last failure was connectivity, not the server's answer. */
        val isOffline: Boolean = false,
        val hasSearched: Boolean = false,
        val suggestions: List<String> = emptyList(),
        /** Expanded page in flight (first page stays visible meanwhile). */
        val isLoadingMore: Boolean = false,
        /** True while a bigger page could add rows (first page full, no error). */
        val canLoadMore: Boolean = false
    )

    private val _searchState = MutableStateFlow(SearchUiState())
    val searchState: StateFlow<SearchUiState> = _searchState.asStateFlow()

    private var searchJob: Job? = null
    private var suggestionsJob: Job? = null

    fun search(query: String) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            _searchState.update {
                it.copy(query = query, isSearching = true, errorMessage = null, isOffline = false)
            }
            // The server already bounds a page and the HTTP client has a
            // patient search budget. A second full request after a timeout
            // doubled upstream load and made a congested server slower.
            val result = musicRepository.searchMusic(query)
            reportServerResult(result)
            result.onSuccess { tracks ->
                _searchState.update {
                    it.copy(
                        results = tracks,
                        isSearching = false,
                        errorMessage = null,
                        isOffline = false,
                        hasSearched = true,
                        // A full first page means the server likely has more.
                        canLoadMore = tracks.size >= com.wearsic.app.network.WearsicHttpApiClient.SEARCH_PAGE_SIZE
                    )
                }
            }.onFailure { err ->
                _searchState.update {
                    it.copy(
                        results = emptyList(),
                        isSearching = false,
                        errorMessage = err.displayMessage("Search failed"),
                        isOffline = err.isOfflineFailure,
                        hasSearched = true,
                        canLoadMore = false
                    )
                }
            }
        }
    }

    /**
     * "Show more": fetches exactly one next page and appends it. Asking for
     * (loaded + pageSize) rows AS WELL AS an offset made the server build a
     * much larger pool than needed (page 2 fetched 30 rows to show 10).
     */
    fun loadMoreResults() {
        val state = _searchState.value
        if (state.isSearching || state.isLoadingMore || !state.canLoadMore) return
        if (state.query.isBlank()) return
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            _searchState.update { it.copy(isLoadingMore = true, errorMessage = null) }
            val pageSize = com.wearsic.app.network.WearsicHttpApiClient.SEARCH_PAGE_SIZE
            val result = musicRepository.searchMusic(state.query, pageSize, state.results.size)
            result.onSuccess { tracks ->
                val known = state.results.map { it.id }.toSet()
                val fresh = tracks.filter { t -> t.id !in known }
                _searchState.update {
                    it.copy(
                        results = it.results + fresh,
                        isLoadingMore = false,
                        errorMessage = null,
                        // Exhausted when the server returned nothing new or a
                        // page smaller than requested.
                        canLoadMore = fresh.isNotEmpty() && tracks.size >= pageSize
                    )
                }
            }.onFailure { err ->
                _searchState.update {
                    it.copy(
                        isLoadingMore = false,
                        errorMessage = err.displayMessage("Could not load more"),
                        isOffline = err.isOfflineFailure,
                        canLoadMore = false
                    )
                }
            }
        }
    }

    fun onSearchTextChanged(text: String) {
        if (text.isBlank()) {
            // Clearing the field (X button or backspace to empty) resets the
            // whole search surface: no suggestions, no results, no error.
            _searchState.update {
                it.copy(
                    query = "",
                    suggestions = emptyList(),
                    results = emptyList(),
                    hasSearched = false,
                    isSearching = false,
                    isLoadingMore = false,
                    canLoadMore = false,
                    errorMessage = null,
                    isOffline = false
                )
            }
            suggestionsJob?.cancel()
            searchJob?.cancel()
            return
        }
        _searchState.update { it.copy(query = text) }
        suggestionsJob?.cancel()
        if (!searchSuggestionsEnabled.value) {
            _searchState.update { it.copy(suggestions = emptyList()) }
            return
        }
        suggestionsJob = viewModelScope.launch {
            delay(300)
            val result = musicRepository.getSuggestions(text.trim())
            result.onSuccess { list ->
                _searchState.update { it.copy(suggestions = list.take(6)) }
            }.onFailure {
                _searchState.update { it.copy(suggestions = emptyList()) }
            }
        }
    }

    // ============================================================================
    // Radio
    // ============================================================================

    sealed interface RadioState {
        data object Idle : RadioState
        data object Loading : RadioState
        /** The generated radio list, ready to play (shown on the Mix tab). */
        data class Ready(val tracks: List<Track>) : RadioState
        data class Error(val message: String) : RadioState
    }

    private val _radioState = MutableStateFlow<RadioState>(RadioState.Idle)
    val radioState: StateFlow<RadioState> = _radioState.asStateFlow()

    private var radioJob: Job? = null

    /** Ids served by recent radio builds (bounded FIFO) so repeat taps keep
     *  surfacing NEW songs instead of re-slicing the same deterministic
     *  related pool. */
    private val recentRadioIds = linkedSetOf<String>()

    private fun rememberRadioIds(ids: Collection<String>) {
        recentRadioIds.addAll(ids)
        while (recentRadioIds.size > 80) {
            recentRadioIds.remove(recentRadioIds.first())
        }
    }

    /**
     * Pick a radio list from [gathered]: same-artist tracks first (coherence),
     * shuffled within each group so every tap surfaces a different selection,
     * with [excludeIds] (queue + recently served radio) fully honored.
     */
    private fun pickRadioTracks(
        gathered: List<Track>,
        seedArtist: String,
        excludeIds: Set<String>,
        targetCount: Int,
    ): List<Track> {
        val pool = gathered.filter { it.id !in excludeIds }.distinctBy { it.id }
        val sameArtist = pool.filter { it.artist.trim().lowercase() == seedArtist }.shuffled()
        val rest = pool.filter { it.artist.trim().lowercase() != seedArtist }.shuffled()
        return (sameArtist + rest).take(targetCount)
    }

    /**
     * Build a REAL mood mix (server /api/mood): the server combines a mood's
     * genre catalog with the user's recent-listening taste profile and
     * excludes the current queue + recently played ids so songs do not
     * repeat. Ready state renders on the Mix tab exactly like radio.
     */
    /**
     * Radio variant used from the QUEUE screen: build the mix, then start
     * playing it immediately (the queue's radio button previously only set
     * the Ready state, which Mix renders — from the queue nothing seemed to
     * happen).
     */
    fun startRadioAndPlay(playbackViewModel: PlaybackViewModel) {
        radioJob?.cancel()
        radioJob = viewModelScope.launch {
            _radioState.value = RadioState.Loading
            val current = playbackViewModel.uiState.value.currentTrack
            if (current.id.isBlank()) {
                _radioState.value = RadioState.Error("Play a song first, then start radio")
                return@launch
            }
            val repo = musicRepository
            val existingIds = playbackViewModel.uiState.value.playlist.map { it.id }.toSet()
            val targetCount = 10
            val recents = runCatching {
                recentRepository.recentTracksFlow.first()
            }.getOrDefault(emptyList())
            val seeds = buildList {
                add(current)
                addAll(recents.filter { it.id != current.id }.take(2))
            }.distinctBy { it.id }.take(3)

            // Gather from ALL seeds (the old early break at targetCount meant
            // only the first seed's related top-10 was ever used — the same
            // list on every tap). Exclusions apply at pick time below.
            val gathered = mutableListOf<Track>()
            for (seed in seeds) {
                val related = repo.getRelated(
                    seed.id,
                    artist = seed.artist.takeIf { it.isNotBlank() },
                    title = seed.title.takeIf { it.isNotBlank() },
                ).getOrDefault(emptyList())
                gathered += related.filter { candidate ->
                    candidate.id !in gathered.map { it.id } &&
                        (candidate.durationMs == 0L || candidate.durationMs in 30_000..900_000)
                }
            }
            val seedArtist = current.artist.trim().lowercase()
            // Every tap must feel new: exclude the queue AND ids served by
            // recent radio builds, shuffled within artist groups. The related
            // pools are deterministic (server-cached), so without this the
            // same top-10 resurfaced on every tap.
            var fresh = pickRadioTracks(gathered, seedArtist, existingIds + recentRadioIds, targetCount)
            if (fresh.isEmpty()) {
                // Pool exhausted by exclusions: forget served ids and rebuild
                // from whatever is left outside the queue, not a dead end.
                recentRadioIds.clear()
                fresh = pickRadioTracks(gathered, seedArtist, existingIds, targetCount)
            }
            if (fresh.isEmpty()) {
                _radioState.value = RadioState.Error("Couldn't build a radio mix — try again")
                return@launch
            }
            rememberRadioIds(fresh.map { it.id })
            _radioState.value = RadioState.Ready(fresh)
            // Append the radio mix to the queue — the currently playing song
            // (and whatever is already queued) stays untouched. Radio should
            // enrich "Up Next", never hijack it.
            playbackViewModel.addToQueue(fresh)
        }
    }

    fun startMood(moodId: String, playbackViewModel: PlaybackViewModel) {
        radioJob?.cancel()
        radioJob = viewModelScope.launch {
            _radioState.value = RadioState.Loading
            val repo = musicRepository
            val current = playbackViewModel.uiState.value.currentTrack
            val queueIds = playbackViewModel.uiState.value.playlist.map { it.id }.toSet()
            val recents = runCatching {
                recentRepository.recentTracksFlow.first()
            }.getOrDefault(emptyList())
            val seeds = buildList {
                if (!current.id.isBlank()) add(current.id)
                addAll(recents.map { it.id })
            }.distinct().take(6)
            val exclude = (queueIds + recents.map { it.id }).toSet()
            val result = repo.getMood(moodId, seeds, exclude.toList())
            result.onSuccess { tracks ->
                val clean = tracks.filter { it.id !in queueIds }.take(20)
                _radioState.value = if (clean.isEmpty()) {
                    RadioState.Error("Couldn't build a mood mix — try again")
                } else {
                    RadioState.Ready(clean)
                }
            }.onFailure { e ->
                _radioState.value = RadioState.Error(e.displayMessage("Could not build mood mix"))
            }
        }
    }

    fun startRadio(playbackViewModel: PlaybackViewModel) {
        val current = playbackViewModel.uiState.value.currentTrack
        radioJob?.cancel()
        radioJob = viewModelScope.launch {
            _radioState.value = RadioState.Loading
            val repo = musicRepository
            val existingIds = playbackViewModel.uiState.value.playlist.map { it.id }.toSet()
            val targetCount = 10

            // Seeds: the current track first (when something is playing),
            // then recent tracks, then favorites — so radio works even when
            // nothing is playing right now. Previously it returned silently
            // when the queue was idle, which is why and Auto radio appeared
            // to do nothing.
            val recents = runCatching {
                recentRepository.recentTracksFlow.first()
            }.getOrDefault(emptyList())
            val favs = _favoritesState.value.tracks
            val seeds = buildList {
                if (!current.id.isBlank()) add(current)
                addAll(recents.filter { it.id != current.id }.take(2))
                addAll(favs.filter { it.id != current.id && it.id !in recents.map { r -> r.id } }.take(2))
            }.distinctBy { it.id }.take(3)

            if (seeds.isEmpty()) {
                _radioState.value = RadioState.Error("Play a song first, then start radio")
                return@launch
            }

            // Gather from ALL seeds (see startRadioAndPlay — the old early
            // break meant only the first seed's top-10 was ever used).
            val gathered = mutableListOf<Track>()
            for (seed in seeds) {
                val related = repo.getRelated(seed.id).getOrDefault(emptyList())
                gathered += related.filter { candidate ->
                    candidate.id !in gathered.map { it.id } &&
                        (candidate.durationMs == 0L || candidate.durationMs in 30_000..900_000)
                }
            }

            // Same-artist first for coherence, shuffled within groups, and
            // excluding the queue + recently served radio ids — repeat taps
            // keep surfacing new songs instead of the same list.
            val seedArtist = current.artist.trim().lowercase()
            var fresh = pickRadioTracks(gathered, seedArtist, existingIds + recentRadioIds, targetCount)
            if (fresh.isEmpty()) {
                recentRadioIds.clear()
                fresh = pickRadioTracks(gathered, seedArtist, existingIds, targetCount)
            }

            val final = if (fresh.size < 3) {
                // Fallback: pad from favorites so radio never returns a
                // nearly-empty set on sparse related data (shuffled, and
                // honoring the same exclusions, so padding varies too).
                val favs = _favoritesState.value.tracks.filter { f ->
                    f.id !in existingIds && f.id !in recentRadioIds && f.id !in fresh.map { it.id }
                }.shuffled()
                (fresh + favs).take(targetCount)
            } else {
                fresh
            }

            if (final.isEmpty()) {
                _radioState.value = RadioState.Error("Couldn't build a radio mix — try again")
                return@launch
            }
            rememberRadioIds(final.map { it.id })
            // Show the generated list on the Mix tab FIRST — the radio card
            // previously added it straight to the queue and returned to Idle,
            // so the user never saw what it was about to play.
            _radioState.value = RadioState.Ready(final)
        }
    }
}

