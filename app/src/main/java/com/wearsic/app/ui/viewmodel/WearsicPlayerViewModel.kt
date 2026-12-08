package com.wearsic.app.ui.viewmodel

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wearsic.app.WearsicApp
import com.wearsic.app.data.ListeningHistoryReporter
import com.wearsic.app.data.db.WearsicDownloadEntity
import com.wearsic.app.model.PlaybackUiState
import com.wearsic.app.model.Track
import com.wearsic.app.network.model.ConnectionTestState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Main ViewModel that coordinates all app functionality.
 * Delegates to specialized ViewModels for better separation of concerns.
 * 
 * This is the refactored version that splits responsibilities into:
 * - PlaybackViewModel: All playback operations
 * - LibraryViewModel: Library browsing (favorites, playlists, albums, artists)
 * - DownloadsViewModel: Download management and storage
 * - SettingsViewModel: Settings and configuration
 */
class WearsicPlayerViewModel(
    application: Application
) : AndroidViewModel(application) {

    // Specialized ViewModels
    val playbackViewModel: PlaybackViewModel
    val libraryViewModel: LibraryViewModel
    val downloadsViewModel: DownloadsViewModel
    val settingsViewModel: SettingsViewModel
    val lyricsViewModel: LyricsViewModel
    val accountViewModel: AccountViewModel

    /** Real listening-history delivery (opt-in, queued, off the playback path). */
    private val historyReporter: ListeningHistoryReporter

    // Legacy properties for backward compatibility
    val uiState: StateFlow<PlaybackUiState> get() = playbackViewModel.uiState
    val downloads: StateFlow<List<WearsicDownloadEntity>> get() = downloadsViewModel.allDownloads
    val completedTracks: StateFlow<List<Track>> get() = downloadsViewModel.completedTracks
    val recentTracks: StateFlow<List<Track>> get() = libraryViewModel.recentTracks
    val serverUrl: StateFlow<String> get() = settingsViewModel.serverUrl
    val apiKey: StateFlow<String> get() = settingsViewModel.apiKey
    val autoCacheEnabled: StateFlow<Boolean> get() = settingsViewModel.autoCacheEnabled
    val offlineLimit: StateFlow<Int> get() = settingsViewModel.offlineLimit
    val connectionTestState: StateFlow<ConnectionTestState> get() = settingsViewModel.connectionTestState
    val searchState: StateFlow<LibraryViewModel.SearchUiState> get() = libraryViewModel.searchState
    val favoritesState: StateFlow<LibraryViewModel.FavoritesUiState> get() = libraryViewModel.favoritesState
    val playlistsState: StateFlow<LibraryViewModel.PlaylistsUiState> get() = libraryViewModel.playlistsState
    val playlistDetailState: StateFlow<LibraryViewModel.PlaylistDetailUiState> get() = libraryViewModel.playlistDetailState
    val albumsState: StateFlow<LibraryViewModel.AlbumsUiState> get() = libraryViewModel.albumsState
    val artistsState: StateFlow<LibraryViewModel.ArtistsUiState> get() = libraryViewModel.artistsState
    val lyricsState: StateFlow<LyricsViewModel.LyricsUiState> get() = lyricsViewModel.state
    val storageStats: StateFlow<DownloadsViewModel.StorageStats> get() = downloadsViewModel.storageStats
    val radioState: StateFlow<LibraryViewModel.RadioState> get() = libraryViewModel.radioState
    val sleepRemainingMs: StateFlow<Long> get() = _sleepRemainingMs

    /**
     * Length the CURRENT sleep timer was set for (0 when off). The Sound
     * screen highlights the exact chip the user picked — guessing from the
     * remaining time matched the wrong chip over time.
     */
    val sleepSetMinutes: StateFlow<Int> get() = _sleepSetMinutes
    // Delegates to the SettingsViewModel's flow: keeping a second copy meant
    // reading the same startup log twice to produce one string.
    val startupHealth: StateFlow<String> get() = settingsViewModel.startupHealth

    // Sleep timer state (kept here as it spans playback and UI)
    private val _sleepRemainingMs = MutableStateFlow(0L)
    private val _sleepSetMinutes = MutableStateFlow(0)
    private var sleepJob: Job? = null

    // Truth for hearts: local favorites plus the connected account's YouTube
    // likes. The two are one set in the UI — a song liked anywhere shows a
    // filled heart, and toggling it writes both sides.
    @Volatile
    private var favoriteIds: Set<String> = emptySet()
    @Volatile
    private var localFavoriteIds: Set<String> = emptySet()
    @Volatile
    private var accountLikedIds: Set<String> = emptySet()

    private fun rebuildFavoriteIds() {
        favoriteIds = localFavoriteIds + accountLikedIds
        val current = playbackViewModel.uiState.value.currentTrack
        if (current.id.isNotBlank()) {
            playbackViewModel.setCurrentTrackFavorite(current.id in favoriteIds)
        }
    }

    init {
        val container = (getApplication<WearsicApp>()).container
        
        // Initialize the specialized ViewModels
        playbackViewModel = PlaybackViewModel(application)
        libraryViewModel = LibraryViewModel(application)
        downloadsViewModel = DownloadsViewModel(application)
        settingsViewModel = SettingsViewModel(application)
        lyricsViewModel = LyricsViewModel(application)
        accountViewModel = AccountViewModel(application)
        historyReporter = ListeningHistoryReporter(
            repository = container.musicRepository,
            queueFile = java.io.File(application.filesDir, "history-events.jsonl"),
            scope = viewModelScope,
        )

        // Sync auto-cache limit to download manager
        viewModelScope.launch {
            settingsViewModel.offlineLimit.collect { limit ->
                downloadsViewModel.setMaxAutoCachedTracks(limit.coerceIn(5, 200))
            }
        }

        // Keep the opt-in preference hot: its StateFlow stops collecting when
        // Settings closes (WhileSubscribed), which would silently reset the
        // value the playback hook below reads.
        viewModelScope.launch { settingsViewModel.shareListening.collect { } }

        // Opt-in listening history: every player state feeds a pure tracker
        // that emits only real Media3 positions (start / periodic progress /
        // seek / pause / end). Delivery is queued and happens off the
        // playback path; the server decides whether it can forward it to
        // YouTube (WEARSIC_SEND_HISTORY) and answers accepted=false otherwise.
        viewModelScope.launch {
            playbackViewModel.uiState.collect { state ->
                historyReporter.onState(state, settingsViewModel.shareListening.value)
            }
        }

        // Opt-in personalization: a like is also sent after 45 s of real
        // playback (a skip never counts) when the Settings option is on.
        viewModelScope.launch {
            val reported = HashSet<String>()
            var pending: Job? = null
            var timingTrackId: String? = null
            playbackViewModel.uiState.collect { state ->
                val track = state.currentTrack
                // A pause cancels the timer: only continuous listening counts.
                if (!state.isPlaying) {
                    pending?.cancel()
                    pending = null
                    timingTrackId = null
                    return@collect
                }
                if (track.id.isBlank() || track.id in reported) return@collect
                // The player emits on every position/buffer tick: restart the
                // timer ONLY when the song changes, or it would never elapse.
                if (track.id == timingTrackId) return@collect
                pending?.cancel()
                timingTrackId = track.id
                pending = launch {
                    delay(45_000)
                    val now = playbackViewModel.uiState.value
                    if (now.currentTrack.id == track.id && now.isPlaying &&
                        settingsViewModel.shareListening.value &&
                        accountViewModel.uiState.value.status?.connected == true &&
                        accountViewModel.rate(track.id, "LIKE")
                    ) {
                        reported.add(track.id)
                    }
                    timingTrackId = null
                }
            }
        }

        // Auto-eviction setup
        viewModelScope.launch {
            playbackViewModel.uiState
                .distinctUntilChanged { old, next -> old.sameExceptPosition(next) }
                .collect { state ->
                    val protectedLocalId = state.currentTrack.id.takeIf {
                        it.isNotBlank() && state.currentTrack.mediaUri.startsWith("/")
                    }
                    downloadsViewModel.setCurrentLocalTrackId(protectedLocalId)
                    if (protectedLocalId != null) {
                        downloadsViewModel.flushPendingDeletions()
                    }
                }
        }

        // Auto-cache on listen
        viewModelScope.launch {
            val autoCachedTrackIds = mutableSetOf<String>()
            var lastTrack: Track? = null
            var trackBecameCurrentAtMs = 0L
            var lastLocalProtectedId: String? = null
            var lastPlayingState: Boolean = false

            playbackViewModel.uiState
                .distinctUntilChanged { old, next -> old.sameExceptPosition(next) }
                .collect { state ->
                    try {
                        val track = state.currentTrack
                        val protectedLocalId = track.id.takeIf {
                            it.isNotBlank() && track.mediaUri.startsWith("/")
                        }
                        if (protectedLocalId != lastLocalProtectedId) {
                            lastLocalProtectedId = protectedLocalId
                            downloadsViewModel.setCurrentLocalTrackId(protectedLocalId)
                            downloadsViewModel.flushPendingDeletions()
                        }
                        if (track.id.isNotBlank()) {
                            val now = SystemClock.elapsedRealtime()
                            // Auto-cache a song AFTER it stops being the one the
                            // user is listening to — never while it is CURRENT.
                            //
                            // The old trigger fired 45s into the song and started a
                            // second full download of the exact bytes the app was
                            // already streaming through the radio. On a weak link
                            // that doubled playback traffic mid-song and the buffer
                            // starved. Now the song is cached when it ends (track
                            // change) or when playback pauses, which is when the
                            // stream is idle — the same listen threshold, none of
                            // the contention.
                            val listenedForMs = now - trackBecameCurrentAtMs
                            val wasPlaying = lastPlayingState
                            lastPlayingState = state.isPlaying
                            if (track.id != lastTrack?.id) {
                                lastTrack?.takeIf { it.id.isNotBlank() }?.let { ended ->
                                    if (listenedForMs >= AUTO_CACHE_LISTEN_MS) {
                                        maybeAutoCacheTrack(ended, autoCachedTrackIds)
                                    }
                                }
                                lastTrack = track
                                recordPlayed(track)
                                trackBecameCurrentAtMs = now
                            } else if (
                                wasPlaying && !state.isPlaying && !state.isBuffering &&
                                listenedForMs >= AUTO_CACHE_LISTEN_MS
                            ) {
                                // Paused (not buffering) — the stream is idle, so
                                // the copy costs nothing the listener can hear.
                                maybeAutoCacheTrack(track, autoCachedTrackIds)
                            }

                            val nextTrack = state.playlist.getOrNull(state.currentTrackIndex + 1)
                            if (nextTrack != null) {
                                warmUpTrack(nextTrack)
                            }
                        }
                    } catch (e: Exception) {
                        android.util.Log.w("WearsicVM", "playback-state handling failed", e)
                    }
                }
        }

        // Hot-swap: the moment any download/AutoCache completes, rewrite queued
        // http items to their local file. Prev/next then start instantly from
        // disk — no server re-fetch, no radio wakeup (battery).
        viewModelScope.launch {
            downloadsViewModel.completedTracks.collect { completed ->
                for (track in completed) {
                    if (track.id.isNotBlank() && track.mediaUri.startsWith("/")) {
                        playbackViewModel.swapQueuedItemToLocalFile(track.id, track.mediaUri)
                    }
                }
            }
        }

        // Favorite hydration: keep hearts truthful to the server. The player
        // heart previously only reflected local taps; now every favorites
        // refresh re-stamps the set and the current track follows it.
        viewModelScope.launch {
            libraryViewModel.refreshFavorites()
            libraryViewModel.favoritesState.collect { fav ->
                localFavoriteIds = fav.tracks.map { it.id }.toSet()
                rebuildFavoriteIds()
            }
        }

        // The account's liked songs are the other half of the same heart: a
        // song liked in YouTube Music (on any device) fills the Wearsic heart.
        viewModelScope.launch {
            accountViewModel.uiState.collect { account ->
                accountLikedIds = account.likedTracks.map { it.id }.toSet()
                rebuildFavoriteIds()
            }
        }
    }

    /** Stamp server favorite truth onto a track entering a queue. */
    private fun applyFavoriteFlags(track: Track): Track {
        if (track.id.isBlank()) return track
        val fav = track.id in favoriteIds
        return if (track.isFavorite == fav) track else track.copy(isFavorite = fav)
    }

    // ============================================================================
    // Sleep Timer
    // ============================================================================

    fun setSleepTimer(minutes: Int) {
        sleepJob?.cancel()
        playbackViewModel.setVolumeScale(1f)
        if (minutes <= 0) {
            _sleepRemainingMs.value = 0L
            _sleepSetMinutes.value = 0
            return
        }
        val durationMs = minutes * 60_000L
        val endsAt = System.currentTimeMillis() + durationMs
        _sleepSetMinutes.value = minutes
        sleepJob = viewModelScope.launch {
            var lastTick = System.nanoTime()
            while (true) {
                val now = System.currentTimeMillis()
                val remaining = endsAt - now
                _sleepRemainingMs.value = remaining.coerceAtLeast(0L)
                if (remaining <= 0L) break

                if (remaining <= 10_000L) {
                    val nowNano = System.nanoTime()
                    val dtSec = ((nowNano - lastTick) / 1_000_000_000f).coerceIn(0.05f, 0.5f)
                    lastTick = nowNano
                    val step = dtSec / 10f
                    val currentVol = 1f - ((10_000f - remaining.toFloat()) / 10_000f)
                    playbackViewModel.setVolumeScale((currentVol - step).coerceIn(0f, 1f))
                    delay(250)
                } else {
                    delay(1000)
                }
            }
            playbackViewModel.pause()
            playbackViewModel.setVolumeScale(1f)
            _sleepRemainingMs.value = 0L
            _sleepSetMinutes.value = 0
        }
    }

    // ============================================================================
    // Settings Delegation
    // ============================================================================

    fun setApiKey(key: String) {
        settingsViewModel.saveApiKey(key)
    }

    fun saveOfflineLimit(limitSongs: Int) {
        settingsViewModel.saveOfflineLimit(limitSongs)
    }

    fun setAutoCacheEnabled(enabled: Boolean) {
        settingsViewModel.setAutoCacheEnabled(enabled)
    }

    fun testConnection(targetUrl: String) {
        settingsViewModel.testConnection(targetUrl)
    }

    fun saveServerUrl(url: String) {
        settingsViewModel.saveServerUrl(url)
    }

    fun toggleHiddenPlaylist(id: String) {
        settingsViewModel.toggleHiddenPlaylist(id)
    }

    // ============================================================================
    // Playback Delegation
    // ============================================================================

    fun playTrack(track: Track) {
        // Same-track tap: never tear down the pipeline — just (re)play.
        // This alone removes the full stop/clear/prepare/play stall that made
        // every re-tap feel like a fresh cold start.
        val current = playbackViewModel.uiState.value
        if (track.id.isNotBlank() && track.id == current.currentTrack.id) {
            if (!current.isPlaying) playbackViewModel.togglePlayPause()
            return
        }
        viewModelScope.launch {
            val localTrack = withContext(Dispatchers.IO) {
                (getApplication<WearsicApp>()).container.downloadRepository.getDownloadedTrack(track.id)
            }
            val trackToPlay = applyFavoriteFlags(localTrack ?: track)
            warmUpTrack(trackToPlay)

            val completed = completedTracks.value
            val completedIndex = completed.indexOfFirst { it.id == trackToPlay.id }
            if (completedIndex >= 0) {
                playbackViewModel.playTracks(completed, completedIndex)
                return@launch
            }

            val results = searchState.value.results
            val resultIndex = results.indexOfFirst { it.id == trackToPlay.id }
            if (resultIndex >= 0) {
                playbackViewModel.playTracks(results, resultIndex)
                return@launch
            }

            playbackViewModel.playTrack(trackToPlay)
        }
    }

    fun addToQueue(track: Track) {
        playbackViewModel.addToQueue(track)
    }

    /**
     * Play ONE picked track and fill the queue with related music (same
     * artist first — the server ranks with artist/title hints). This is the
     * "search tap" path: it deliberately does NOT reuse the search result
     * list as the queue, which is what made a searched song play random
     * other-artist hits after it. Related loads in the background and is
     * appended AFTER the current track so the picked song always plays first.
     */
    fun playTrackWithRelatedQueue(track: Track) {
        viewModelScope.launch {
            val container = (getApplication<WearsicApp>()).container
            val localTrack = withContext(Dispatchers.IO) {
                container.downloadRepository.getDownloadedTrack(track.id)
            }
            val trackToPlay = applyFavoriteFlags(localTrack ?: track)
            // 1) Play the picked song immediately (single-track queue).
            playbackViewModel.playTrack(trackToPlay)
            warmUpTrack(trackToPlay)
            // 2) Background-fill the queue with related music (optional — a
            //    failure or empty set must never disturb what is playing).
            val related = runCatching {
                container.musicRepository.getRelated(
                    trackToPlay.id,
                    artist = trackToPlay.artist.takeIf { it.isNotBlank() },
                    title = trackToPlay.title.takeIf { it.isNotBlank() },
                )
            }.getOrNull()?.getOrNull().orEmpty()
            val filtered = related
                .filter { it.id != trackToPlay.id }
                .distinctBy { it.id }
                .take(15)
            if (filtered.isNotEmpty()) {
                playbackViewModel.addToQueue(filtered)
            }
        }
    }

    /**
     * Queue ONE track with local-file resolution: a downloaded track is queued
     * as its file (instant later playback), never as a re-streamable http URI.
     */
    fun queueTrack(track: Track) {
        viewModelScope.launch {
            val local = withContext(Dispatchers.IO) {
                (getApplication<WearsicApp>()).container.downloadRepository.getDownloadedTrack(track.id)
            }
            playbackViewModel.addToQueue(applyFavoriteFlags(local ?: track))
        }
    }

    /**
     * Plays a whole list in shuffled order. Used by the "Shuffle all"
     * shortcuts on Favorites.
     */
    /**
     * Shuffle into the queue. When something is already playing with an
     * existing queue, APPEND the shuffled songs so playback is uninterrupted;
     * otherwise start a fresh shuffled queue.
     */
    fun playTracksShuffled(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        val shuffled = tracks.shuffled()
        val state = playbackViewModel.uiState.value
        if (state.currentTrack.id.isNotBlank() && state.playlist.isNotEmpty()) {
            playbackViewModel.addToQueue(shuffled)
        } else {
            playTracksFromList(shuffled, 0)
        }
    }

    fun playTracksFromList(tracks: List<Track>, startIndex: Int = 0) {
        viewModelScope.launch {
            val container = (getApplication<WearsicApp>()).container
            // ONE batched Room query (not N serial lookups on the tap path),
            // then stamp server favorite flags onto the whole queue at once.
            val localById = withContext(Dispatchers.IO) {
                container.downloadRepository.getCompletedTracksById(tracks.map { it.id })
            }
            val resolved = tracks.map { t -> applyFavoriteFlags(localById[t.id] ?: t) }
            if (resolved.isNotEmpty()) {
                warmUpTrack(resolved[startIndex.coerceIn(0, resolved.lastIndex)])
            }
            playbackViewModel.playTracks(resolved, startIndex.coerceIn(0, resolved.lastIndex))
        }
    }

    fun removeFromQueue(index: Int) {
        playbackViewModel.removeFromQueue(index)
    }

    fun seekToQueueItem(index: Int) {
        playbackViewModel.seekToQueueItem(index)
    }

    fun clearQueue() {
        playbackViewModel.clearQueue()
    }

    fun togglePlayPause() {
        playbackViewModel.togglePlayPause()
    }

    fun skipToNext() {
        playbackViewModel.skipToNext()
    }

    fun skipToPrevious() {
        playbackViewModel.skipToPrevious()
    }

    fun seekTo(positionMs: Long) {
        playbackViewModel.seekTo(positionMs)
    }

    fun seekForward() {
        playbackViewModel.seekForward()
    }

    fun seekBack() {
        playbackViewModel.seekBack()
    }

    fun toggleShuffle() {
        playbackViewModel.toggleShuffle()
    }

    fun cycleRepeatMode() {
        playbackViewModel.cycleRepeatMode()
    }

    fun setVolumeScale(volume: Float) {
        playbackViewModel.setVolumeScale(volume)
    }

    fun refreshOutputDevice() {
        playbackViewModel.refreshOutputDevice()
    }

    fun handleTileAction(action: String) {
        playbackViewModel.handleTileAction(action)
    }

    // ============================================================================
    // Library Delegation
    // ============================================================================

    fun search(query: String) {
        libraryViewModel.search(query)
    }

    fun onSearchTextChanged(text: String) {
        libraryViewModel.onSearchTextChanged(text)
    }

    fun refreshFavorites() {
        libraryViewModel.refreshFavorites()
    }

    fun removeFavorite(trackId: String) {
        libraryViewModel.removeFavorite(trackId)
    }

    /**
     * Removes a song from the unified Favorites list: local store first, and
     * the YouTube like too when an account powers the list. Keeping both in
     * step means a song removed here stays removed on the next refresh.
     */
    fun removeFavoriteEverywhere(trackId: String) {
        viewModelScope.launch {
            if (accountViewModel.uiState.value.status?.connected == true) {
                accountViewModel.editPlaylist(
                    playlistId = "account:liked",
                    action = "remove",
                    videoIds = listOf(trackId),
                )
            }
            libraryViewModel.removeFavorite(trackId)
        }
    }

    fun refreshLibrary() {
        libraryViewModel.refreshLibrary()
    }

    fun loadPlaylistTracks(playlistId: String) {
        libraryViewModel.loadPlaylistTracks(playlistId)
    }

    fun removeTrackFromPlaylist(playlistId: String, trackId: String) {
        libraryViewModel.removeTrackFromPlaylist(playlistId, trackId)
    }

    fun removePlaylist(id: String) {
        libraryViewModel.removePlaylist(id)
    }

    fun createPlaylist(name: String) {
        libraryViewModel.createPlaylist(name)
    }

    fun createPlaylistAndAdd(name: String, track: Track?) {
        libraryViewModel.createPlaylistAndAdd(name, track)
    }

    fun addToPlaylist(playlistId: String, track: Track) {
        libraryViewModel.addToPlaylist(playlistId, track)
    }

    fun searchAlbums(query: String) {
        libraryViewModel.searchAlbums(query)
    }

    fun refreshArtists() {
        libraryViewModel.refreshArtists()
    }

    fun startRadio() {
        libraryViewModel.startRadio(playbackViewModel)
    }

    /** Queue-screen radio: build + play the mix immediately. */
    fun startRadioAndPlay() {
        libraryViewModel.startRadioAndPlay(playbackViewModel)
    }

    fun startMood(moodId: String) {
        libraryViewModel.startMood(moodId, playbackViewModel)
    }

    // ============================================================================
    // Downloads Delegation
    // ============================================================================

    fun startDownload(track: Track) {
        downloadsViewModel.startDownload(track)
    }

    fun cancelDownload(trackId: String) {
        downloadsViewModel.cancelDownload(trackId)
    }

    fun deleteDownload(trackId: String) {
        downloadsViewModel.deleteDownload(trackId)
    }

    fun clearAllDownloads() {
        downloadsViewModel.clearAllDownloads()
    }

    fun clearAutoCachedDownloads() {
        downloadsViewModel.clearAutoCachedDownloads()
    }

    fun refreshStorageStats() {
        downloadsViewModel.refreshStorageStats()
    }

    fun isDownloading(trackId: String): Boolean {
        return downloadsViewModel.isDownloading(trackId)
    }

    // ============================================================================
    // Favorite Toggle
    // ============================================================================

    /** In-flight favorite toggles. Rapid double taps previously raced each
     *  other (POST + DELETE in opposite orders — the end state only "worked"
     *  because the last write happened to win, while the icon flip-flopped
     *  and the server saw twice the traffic for one intent). One toggle per
     *  track at a time. */
    private val favoriteTogglesInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun toggleFavorite() {
        val track = playbackViewModel.uiState.value.currentTrack
        if (track.id.isBlank()) return
        if (!favoriteTogglesInFlight.add(track.id)) return // toggle already running
        val targetFavorite = !track.isFavorite
        playbackViewModel.setCurrentTrackFavorite(targetFavorite)

        // Local-first: the library store writes to Room immediately and the
        // server backup push is fire-and-forget, so the UI never waits for
        // the network. On push failure we don't revert the UI — favorites
        // are watched-local by design.
        viewModelScope.launch {
            try {
                if (!writeAccountRating(track, targetFavorite)) {
                    playbackViewModel.setCurrentTrackFavorite(!targetFavorite)
                    return@launch
                }
                libraryViewModel.setFavorite(track, targetFavorite)
            } finally {
                favoriteTogglesInFlight.remove(track.id)
            }
        }
    }

    /**
     * Favorite toggle for ANY track (action sheets, lists) — decided by server
     * truth ([favoriteIds]), not by the possibly-stale row flag. Refreshes the
     * set on success so hearts everywhere converge.
     */
    fun toggleFavoriteFor(track: Track) {
        if (track.id.isBlank()) return
        if (!favoriteTogglesInFlight.add(track.id)) return // toggle already running
        viewModelScope.launch {
            try {
                val targetFavorite = track.id !in favoriteIds
                if (!writeAccountRating(track, targetFavorite)) return@launch
                libraryViewModel.setFavorite(track, targetFavorite)
            } finally {
                favoriteTogglesInFlight.remove(track.id)
            }
        }
    }

    /**
     * When a YouTube Music account is connected the heart is ALSO the YouTube
     * like: write it first and report whether YouTube accepted it. Without an
     * account this is a no-op returning true (pure Wearsic favourite).
     */
    private suspend fun writeAccountRating(track: Track, favorite: Boolean): Boolean {
        if (accountViewModel.uiState.value.status?.connected != true) return true
        val ok = accountViewModel.rate(track.id, if (favorite) "LIKE" else "INDIFFERENT")
        if (!ok) accountViewModel.reportError("YouTube did not accept the like")
        return ok
    }

    // ============================================================================
    // Internal Helpers
    // ============================================================================

    private fun recordPlayed(track: Track) {
        viewModelScope.launch {
            (getApplication<WearsicApp>()).container.recentRepository.recordPlayed(track)
        }
    }

    private fun maybeAutoCacheTrack(track: Track, evaluatedTrackIds: MutableSet<String>) {
        // The playback state flow re-emits every ~2 s while playing, so this is
        // reached on every tick once a track has been listened to long enough.
        // Without this check the whole guard chain below re-ran — and
        // startDownload was requested again — for a track already handled.
        if (track.id in evaluatedTrackIds) return
        if (!settingsViewModel.autoCacheEnabled.value) return
        if (!track.mediaUri.startsWith("http")) return
        if (!isNetworkAvailable()) return

        if (downloadsViewModel.isDownloading(track.id)) return
        if (completedTracks.value.any { it.id == track.id }) return

        evaluatedTrackIds.add(track.id)
        downloadsViewModel.startDownload(track, autoCached = true)
    }

    private fun isNetworkAvailable(): Boolean {
        return try {
            val connectivityManager = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
            capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    private var lastWarmUpTrackId: String? = null

    /**
     * Resolve a track ahead of playback (server-side cache + CDN warm) WITHOUT
     * transferring audio.
     *
     * The old implementation requested `/api/stream/{id}` with
     * `Range: bytes=0-0`. The proxy runs tiny-window requests to the natural
     * EOF (clamping was live-tested and left the socket silent), so that probe
     * relayed the ENTIRE song until the client hang-up was noticed. On a LAN
     * that is free; over Tailscale Funnel it competed with the real playback
     * request and threw away the connection (an abandoned body is never reused,
     * so playback paid a fresh TLS handshake) — exactly the slow funnel start
     * this replaces. `/api/prewarm` answers with a few bytes of JSON instead.
     */
    private fun warmUpTrack(nextTrack: Track) {
        if (!nextTrack.mediaUri.startsWith("http")) return
        // The playback state flow re-emits every ~2s while playing; without
        // this guard every emission re-fired a warm-up request — noise that
        // burned the server's rate limiter and made the watch's radio work for
        // nothing. Warm each target at most once.
        if (nextTrack.id == lastWarmUpTrackId) return
        if (!isNetworkAvailable()) {
            lastWarmUpTrackId = nextTrack.id
            return
        }
        lastWarmUpTrackId = nextTrack.id
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                (getApplication<WearsicApp>()).container.musicRepository.prewarmTrack(nextTrack.id)
            }
        }
    }

    // ============================================================================
    // Lifecycle
    // ============================================================================

    override fun onCleared() {
        sleepJob?.cancel()
        // These child ViewModels are constructed directly rather than through a
        // ViewModelStore, so the framework never calls their onCleared(). Without
        // this the MediaController, its coroutine scope and any in-flight
        // download jobs outlive the screen.
        playbackViewModel.release()
        downloadsViewModel.release()
        // These children are constructed directly (not through a ViewModelStore),
        // so their scopes must be torn down here too — otherwise their DataStore
        // collectors and stateIn jobs live until process death.
        libraryViewModel.release()
        settingsViewModel.release()
        super.onCleared()
    }

    companion object {
        private const val AUTO_CACHE_LISTEN_MS = 45_000L
    }
}

