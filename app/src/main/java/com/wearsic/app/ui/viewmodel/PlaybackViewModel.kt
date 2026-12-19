package com.wearsic.app.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wearsic.app.di.AppContainer
import com.wearsic.app.media.WearsicPlaybackController
import com.wearsic.app.media.audio.EqualizerManager
import com.wearsic.app.model.PlaybackUiState
import com.wearsic.app.model.Track
import com.wearsic.app.tile.TilePlaybackStore
import com.wearsic.app.tile.WearsicTileService
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * ViewModel responsible for playback state and control.
 * Handles all player operations: play, pause, skip, seek, shuffle, repeat, volume.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModel(application: Application) : AndroidViewModel(application) {

    private val playbackController =
        ((application as? com.wearsic.app.WearsicApp)?.container ?: AppContainer.shared(application))
            .playbackController

    val uiState: StateFlow<PlaybackUiState> = playbackController.uiState

    init {
        // Feed the Wear OS tile. Position ticks alone never refresh it —
        // only track/play-state identity changes ask the system to
        // re-render (TilePlaybackStore.update reports exactly that).
        viewModelScope.launch {
            uiState.collect { state ->
                val track = state.currentTrack
                val changed = TilePlaybackStore.update(
                    title = track.title,
                    artist = track.artist,
                    isPlaying = state.isPlaying,
                    hasTrack = track.id.isNotBlank(),
                    trackId = track.id,
                    artworkUrl = track.artworkUrl?.takeIf { it.isNotBlank() },
                    progressFraction = if (state.durationMs > 0) {
                        state.currentPositionMs.toFloat() / state.durationMs
                    } else {
                        0f
                    },
                )
                if (changed) {
                    WearsicTileService.requestRefresh(getApplication())
                }
            }
        }

        // Loudness normalization: per-track EBU R128 gain from the server
        // (measured once, cached there), applied via LoudnessEnhancer.
        // flatMapLatest cancels the previous track's fetch when the track
        // or the toggle changes, so a stale gain can never land on the
        // wrong song. Unmeasured tracks (null) simply play at unity gain
        // this once; the server measures in the background for next time.
        // Failed fetches (server unreachable) are remembered for the
        // session so a phone-off listening stretch doesn't re-request
        // (and re-wake the radio) on every single track change.
        val container = (application as? com.wearsic.app.WearsicApp)?.container
            ?: AppContainer.shared(application)
        val loudnessMissedTracks = mutableSetOf<String>()
        viewModelScope.launch {
            combine(
                uiState.map { it.currentTrack.id }.distinctUntilChanged(),
                container.preferencesRepository.loudnessNormalizationFlow,
            ) { trackId, enabled -> trackId to enabled }
                .flatMapLatest { (trackId, enabled) ->
                    val alreadyMissed = synchronized(loudnessMissedTracks) { trackId in loudnessMissedTracks }
                    if (!enabled || trackId.isBlank() || alreadyMissed) {
                        flowOf<Pair<Boolean, Double?>>(enabled to null)
                    } else {
                        kotlinx.coroutines.flow.flow {
                            val result = container.musicRepository.getLoudnessGain(trackId)
                            if (result.isFailure) {
                                synchronized(loudnessMissedTracks) {
                                    if (loudnessMissedTracks.size > 256) loudnessMissedTracks.clear()
                                    loudnessMissedTracks += trackId
                                }
                            }
                            emit(enabled to result.getOrNull())
                        }
                    }
                }
                .collect { (enabled, gain) ->
                    EqualizerManager.setLoudnessNormalization(enabled = enabled, gainDb = gain)
                }
        }
    }

    // ============================================================================
    // Playback Control
    // ============================================================================

    fun playTrack(track: Track) {
        playbackController.playTrack(track)
    }

    fun playTracks(tracks: List<Track>, startIndex: Int = 0) {
        playbackController.playTracks(tracks, startIndex)
    }

    fun playTracksFromList(tracks: List<Track>, startIndex: Int = 0) {
        playTracks(tracks, startIndex)
    }

    fun addToQueue(track: Track) {
        playbackController.addToQueue(listOf(track))
    }

    fun addToQueue(tracks: List<Track>) {
        playbackController.addToQueue(tracks)
    }

    fun removeFromQueue(index: Int) {
        playbackController.removeFromQueue(index)
    }

    fun seekToQueueItem(index: Int) {
        playbackController.seekToQueueItem(index)
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        playbackController.moveQueueItem(fromIndex, toIndex)
    }

    fun clearQueue() {
        playbackController.clearQueue()
    }

    fun togglePlayPause() {
        playbackController.togglePlayPause()
    }

    fun pause() {
        playbackController.pause()
    }

    fun skipToNext() {
        playbackController.skipToNext()
    }

    fun skipToPrevious() {
        playbackController.skipToPrevious()
    }

    fun seekTo(positionMs: Long) {
        playbackController.seekTo(positionMs)
    }

    fun seekForward() {
        playbackController.seekForward()
    }

    fun seekBack() {
        playbackController.seekBack()
    }

    // ============================================================================
    // Playback Settings
    // ============================================================================

    fun toggleShuffle() {
        playbackController.toggleShuffle()
    }

    fun cycleRepeatMode() {
        playbackController.cycleRepeatMode()
    }

    fun setVolumeScale(volume: Float) {
        playbackController.setVolumeScale(volume.coerceIn(0f, 1f))
    }

    // ============================================================================
    // Track Metadata
    // ============================================================================

    fun toggleFavorite() {
        playbackController.toggleFavorite()
    }

    fun setCurrentTrackFavorite(isFavorite: Boolean) {
        playbackController.setCurrentTrackFavorite(isFavorite)
    }

    fun swapQueuedItemToLocalFile(trackId: String, localFilePath: String) {
        playbackController.swapQueuedItemToLocalFile(trackId, localFilePath)
    }

    // ============================================================================
    // Output Device
    // ============================================================================

    fun refreshOutputDevice() {
        playbackController.refreshOutputDevice()
    }

    // ============================================================================
    // Tile Actions
    // ============================================================================

    fun handleTileAction(action: String) {
        // Delegate: the controller now BUFFERS taps that arrive before the
        // MediaController is live (up to INITIAL_CONNECTION_TIMEOUT_MS) and
        // replays them once connected. The old direct switch was a silent
        // no-op whenever the tap landed during a cold start, so tile presses
        // regularly did nothing.
        playbackController.handleTileAction(action)
    }

    // ============================================================================
    // Lifecycle
    // ============================================================================

    /**
     * Releases the [WearsicPlaybackController] (MediaController + its coroutine
     * scope).
     *
     * Public because this ViewModel is constructed directly by
     * WearsicPlayerViewModel rather than through a ViewModelStore, so the
     * framework never calls [onCleared] on it — the parent has to drive
     * teardown explicitly. Safe to call more than once.
     */
    fun release() {
        // The controller is the process-wide AppContainer singleton
        // (shared with the tile trampoline) — it lives and dies with the
        // process, so ViewModel teardown must not tear it down.
    }

    override fun onCleared() {
        release()
        super.onCleared()
    }
}
