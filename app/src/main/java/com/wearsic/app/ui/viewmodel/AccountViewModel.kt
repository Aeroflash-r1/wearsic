package com.wearsic.app.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wearsic.app.WearsicApp
import com.wearsic.app.di.AppContainer
import com.wearsic.app.model.AccountArtist
import com.wearsic.app.model.AccountArtistDetail
import com.wearsic.app.model.AccountMix
import com.wearsic.app.model.AccountPlaylist
import com.wearsic.app.model.AccountShelf
import com.wearsic.app.model.AccountStatus
import com.wearsic.app.model.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * YouTube Music account state for the watch: connection summary, liked
 * songs and the home feed. The cookie itself never reaches the watch; the
 * server holds it and the watch only sees [AccountStatus].
 */
class AccountViewModel(application: Application) : AndroidViewModel(application) {

    private val container = (application as? WearsicApp)?.container
        ?: AppContainer.shared(application)
    private val musicRepository = container.musicRepository
    private val favoriteRepository = container.favoriteRepository

    data class AccountUiState(
        val loading: Boolean = false,
        val status: AccountStatus? = null,
        val likedTracks: List<Track> = emptyList(),
        val homeTracks: List<Track> = emptyList(),
        val mixes: List<AccountMix> = emptyList(),
        val playlists: List<AccountPlaylist> = emptyList(),
        val recommendedPlaylists: List<AccountPlaylist> = emptyList(),
        val artists: List<AccountArtist> = emptyList(),
        val artistDetail: AccountArtistDetail? = null,
        val artistLoading: Boolean = false,
        val artistError: String? = null,
        val homeShelves: List<AccountShelf> = emptyList(),
        val error: String? = null,
        /** Where the cookie is pasted: the server's /setup page. */
        val setupUrl: String = "",
    )

    private val _uiState = MutableStateFlow(AccountUiState())
    val uiState: StateFlow<AccountUiState> = _uiState.asStateFlow()

    /** Throttles the resume refresh so reopening the app does not hammer the
     *  account API; an explicit refresh chip bypasses it. */
    @Volatile
    private var lastFullRefreshAtMs: Long = 0L

    /** Last attempt to re-check a status that was missing or disconnected. */
    @Volatile
    private var lastStatusRetryAtMs: Long = 0L

    init {
        refresh()
    }

    /** Re-checks the account and reloads liked/home tracks when connected. */
    fun refresh() {
        viewModelScope.launch {
            _uiState.update { it.copy(loading = true, error = null) }
            val serverUrl = musicRepository.getServerUrl().trimEnd('/')
            _uiState.update { it.copy(setupUrl = "$serverUrl/setup") }
            val status = musicRepository.getAccountStatus()
            status.fold(
                onSuccess = { account ->
                    _uiState.update { it.copy(status = account) }
                    if (account.connected) {
                        loadMusic(serverUrl)
                    } else {
                        _uiState.update {
                            it.copy(
                                loading = false,
                                likedTracks = emptyList(),
                                homeTracks = emptyList(),
                                mixes = emptyList(),
                                playlists = emptyList(),
                                recommendedPlaylists = emptyList(),
                                artists = emptyList(),
                                homeShelves = emptyList(),
                                error = account.error,
                            )
                        }
                    }
                },
                onFailure = { e ->
                    _uiState.update {
                        it.copy(loading = false, error = e.message ?: "Could not reach the server")
                    }
                },
            )
        }
    }

    /**
     * "Show more" on the Mix screen: refetch with a bigger limit. The
     * mixed-for-you page holds ~41 cards and the server caps at what YouTube
     * returns, so asking for more is safe.
     */
    fun loadMoreMixes() {
        val current = _uiState.value
        if (current.loading || current.status?.connected != true) return
        val nextLimit = (current.mixes.size + 30).coerceAtMost(100)
        viewModelScope.launch {
            _uiState.update { it.copy(loading = true) }
            val more = musicRepository.getAccountMixes(limit = nextLimit)
            _uiState.update {
                it.copy(
                    loading = false,
                    mixes = more.getOrElse { _ -> it.mixes },
                    error = more.exceptionOrNull()?.message ?: it.error,
                )
            }
        }
    }

    private suspend fun loadMusic(serverUrl: String) = coroutineScope {
        // These are independent server reads. Running them together turns a
        // cold account refresh from the SUM of seven round trips into roughly
        // the slowest one — on a watch that is the difference between ~1s and
        // several seconds before the Mix tab has anything to show.
        val liked = async { musicRepository.getAccountLiked(limit = 50) }
        val home = async { musicRepository.getAccountHome(limit = 25) }
        val mixes = async { musicRepository.getAccountMixes(limit = 30) }
        val playlists = async { musicRepository.getAccountPlaylists(limit = 25) }
        val recommended = async { musicRepository.getAccountRecommendedPlaylists(limit = 10) }
        val artists = async { musicRepository.getAccountArtists(limit = 25) }
        val shelves = async { musicRepository.getAccountHomeFeed() }

        val likedResult = liked.await()
        val likedTracks = likedResult.getOrElse { emptyList() }
        val homeTracks = home.await().getOrElse { emptyList() }
        val mixItems = mixes.await().getOrElse { emptyList() }
        val playlistItems = playlists.await().getOrElse { emptyList() }
        val recommendedItems = recommended.await().getOrElse { emptyList() }
        val artistItems = artists.await().getOrElse { emptyList() }
        val homeShelfItems = shelves.await().getOrElse { emptyList() }
        _uiState.update {
            it.copy(
                loading = false,
                likedTracks = likedTracks,
                homeTracks = homeTracks,
                mixes = mixItems,
                playlists = playlistItems,
                recommendedPlaylists = recommendedItems,
                artists = artistItems,
                homeShelves = homeShelfItems,
                error = likedResult.exceptionOrNull()?.message,
            )
        }
        // One-time-per-connect bridge: any local Wearsic favorite that is not
        // yet a YouTube like is pushed up, so Favorites and Liked Music start
        // from the same set. Failures stay local (the heart retries later).
        pushLocalFavoritesToLikes(likedTracks.mapTo(HashSet()) { it.id })
        // Keep the URL in state even when only the music failed.
        _uiState.update { if (it.setupUrl.isBlank()) it.copy(setupUrl = "$serverUrl/setup") else it }
        lastFullRefreshAtMs = System.currentTimeMillis()
    }

    /**
     * Called when the app returns to the foreground. YouTube's own picks move
     * slowly, so a 30-minute throttle keeps "New for you" fresh without
     * spending battery on every glance. A missing or disconnected status is
     * retried sooner: returning early on it is what pinned the account to
     * "disconnected" for the rest of the session after one failed check, and
     * the heart then silently wrote local favorites only.
     */
    fun refreshIfStale(maxAgeMs: Long = 30 * 60 * 1000L) {
        val state = _uiState.value
        if (state.loading) return
        val age = System.currentTimeMillis() - lastFullRefreshAtMs
        if (state.status?.connected != true) {
            if (age < STATUS_RETRY_MS) return
            refresh()
            return
        }
        if (age < maxAgeMs) return
        refresh()
    }

    /**
     * True when the account is connected, re-checking a stale or missing
     * status at most once a minute. Callers that need a working account (the
     * like heart) must not trust a cached "disconnected" forever: the server
     * may simply have been unreachable when it was cached.
     */
    suspend fun ensureConnected(): Boolean {
        if (_uiState.value.status?.connected == true) return true
        val now = System.currentTimeMillis()
        if (now - lastStatusRetryAtMs < STATUS_RETRY_MS) return false
        lastStatusRetryAtMs = now
        val status = musicRepository.getAccountStatus().getOrNull() ?: return false
        _uiState.update { it.copy(status = status) }
        return status.connected
    }

    /**
     * Cheap refresh path for the "New for you" refresh chip: re-reads only
     * the account home picks, not likes/playlists/artists.
     */
    fun refreshPicks() {
        if (_uiState.value.status?.connected != true) return
        viewModelScope.launch {
            val home = musicRepository.getAccountHome(limit = 25, refresh = true)
            val shelves = musicRepository.getAccountHomeFeed()
            _uiState.update { state ->
                state.copy(
                    homeTracks = home.getOrElse { state.homeTracks },
                    homeShelves = shelves.getOrElse { state.homeShelves },
                )
            }
            lastFullRefreshAtMs = System.currentTimeMillis()
        }
    }

    /**
     * Pushes local favorites that YouTube does not know about yet. Runs on
     * every successful account refresh and is idempotent: only missing ids
     * are sent, and the local store stays authoritative.
     */
    private suspend fun pushLocalFavoritesToLikes(likedIds: Set<String>) {
        val local = favoriteRepository.favoriteTracksFlow.first()
        val missing = local.map { it.id }
            .filter { it.isNotBlank() && it !in likedIds }
            .distinct()
        if (missing.isEmpty()) return
        missing.chunked(50).forEach { batch ->
            musicRepository.editAccountPlaylist("account:liked", "add", batch)
        }
    }

    /**
     * Loads a mix's tracks and hands them to [onLoaded] on the main thread.
     * The UI plays them; this ViewModel owns no player.
     */
    fun loadMix(mixId: String, onLoaded: (List<Track>) -> Unit) {
        viewModelScope.launch {
            _uiState.update { it.copy(loading = true, error = null) }
            musicRepository.getAccountMixTracks(mixId).fold(
                onSuccess = { tracks ->
                    _uiState.update { it.copy(loading = false) }
                    if (tracks.isNotEmpty()) onLoaded(tracks)
                    else _uiState.update { it.copy(error = "This mix is empty") }
                },
                onFailure = { e ->
                    _uiState.update { it.copy(loading = false, error = e.message ?: "Could not load the mix") }
                },
            )
        }
    }

    /**
     * Rates a song on YouTube Music (LIKE / DISLIKE / INDIFFERENT). Called by
     * the heart when an account is connected; returns false when YouTube
     * refused so the caller can roll its optimistic UI back.
     */
    suspend fun rate(videoId: String, rating: String): Boolean {
        val ok = musicRepository.rateTrack(videoId, rating).getOrDefault(false)
        if (ok && rating != "LIKE") {
            // The heart just unliked: drop it from the account-liked set so
            // the unified heart/Favorites list cannot keep showing it while
            // the next refresh is still in flight.
            _uiState.update { state ->
                state.copy(likedTracks = state.likedTracks.filterNot { it.id == videoId })
            }
        }
        return ok
    }

    /**
     * Adds/removes songs on an account playlist (the liked-songs ref edits
     * the like feed). Keeps the local liked list honest and reports the
     * outcome so a screen can reload or roll back.
     */
    fun editPlaylist(
        playlistId: String,
        action: String,
        videoIds: List<String>,
        onResult: (Boolean) -> Unit = {},
    ) {
        viewModelScope.launch {
            val ok = musicRepository.editAccountPlaylist(playlistId, action, videoIds)
                .getOrDefault(false)
            if (ok) {
                when {
                    playlistId == "account:liked" && action == "remove" ->
                        _uiState.update { state ->
                            state.copy(likedTracks = state.likedTracks.filterNot { it.id in videoIds })
                        }
                    playlistId == "account:liked" && action == "add" ->
                        musicRepository.getAccountLiked(limit = 50).onSuccess { tracks ->
                            _uiState.update { it.copy(likedTracks = tracks) }
                        }
                }
            }
            onResult(ok)
        }
    }

    /** Saves/removes an item (song, album, playlist, artist) in the library. */
    fun setLibrary(action: String, type: String, id: String, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            onResult(musicRepository.setAccountLibrary(action, type, id).getOrDefault(false))
        }
    }

    /** Loads a YouTube Music artist's real catalog (portrait + all songs). */
    fun loadArtist(artistId: String) {
        if (_uiState.value.artistLoading) return
        // Same artist already on screen (e.g. coming back from the player):
        // keep it instead of blanking the page and refetching the catalog.
        if (_uiState.value.artistDetail?.id == artistId && _uiState.value.artistError == null) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    artistLoading = true,
                    artistError = null,
                    // Keep the old portrait while the new one loads; only the
                    // id decides whether it belongs to another artist.
                    artistDetail = it.artistDetail?.takeIf { d -> d.id == artistId },
                )
            }
            musicRepository.getAccountArtist(artistId).fold(
                onSuccess = { detail ->
                    _uiState.update { it.copy(artistLoading = false, artistDetail = detail) }
                },
                onFailure = { e ->
                    _uiState.update {
                        it.copy(artistLoading = false, artistError = e.message ?: "Could not load the artist")
                    }
                },
            )
        }
    }

    fun reportError(message: String) {
        _uiState.update { it.copy(error = message) }
    }

    /** Clears the stored cookie on the server (the watch itself holds none). */
    fun signOut() {
        viewModelScope.launch {
            _uiState.update { it.copy(loading = true, error = null) }
            musicRepository.clearAccountCookie().fold(
                onSuccess = { status ->
                    _uiState.update {
                        it.copy(
                            loading = false,
                            status = status,
                            likedTracks = emptyList(),
                            homeTracks = emptyList(),
                            mixes = emptyList(),
                            homeShelves = emptyList(),
                        )
                    }
                },
                onFailure = { e ->
                    _uiState.update { it.copy(loading = false, error = e.message ?: "Could not sign out") }
                },
            )
        }
    }

    private companion object {
        /** How often a missing/disconnected account status may be re-checked. */
        const val STATUS_RETRY_MS = 60 * 1000L
    }
}
