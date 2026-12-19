package com.wearsic.app.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wearsic.app.di.AppContainer
import com.wearsic.app.model.LyricLine
import com.wearsic.app.model.LyricsMode
import com.wearsic.app.model.Track
import com.wearsic.app.model.displayMessage
import com.wearsic.app.model.isOfflineFailure
import com.wearsic.app.model.withPlausibleSync
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Lyrics state for the player's scroll-up lyrics view.
 *
 * Deliberately lazy: nothing is fetched until the user actually reveals the
 * lyrics (on-demand, once per track). A track change resets the state; the
 * same track never re-fetches (the server caches too).
 */
class LyricsViewModel(application: Application) : AndroidViewModel(application) {

    private val container = (application as? com.wearsic.app.WearsicApp)?.container
        ?: AppContainer.shared(application)
    private val musicRepository = container.musicRepository
    private val lyricsStore = container.lyricsStore
    private val preferencesRepository = container.preferencesRepository

    data class LyricsUiState(
        val trackId: String = "",
        val mode: LyricsMode = LyricsMode.Unavailable,
        val source: String? = null,
        val lines: List<LyricLine> = emptyList(),
        val isLoading: Boolean = false,
        val errorMessage: String? = null,
        /** True when the last failure was connectivity, not a missing lyric. */
        val isOffline: Boolean = false,
        /**
         * English translations parallel to [lines] (same order/count), or
         * null when showing originals only. Rendered UNDER each original
         * line, so sync/highlight keeps using the original timestamps.
         */
        val translationLines: List<String>? = null,
        /** Active translation target ("en"), null when showing originals only. */
        val translationTarget: String? = null,
        /**
         * True when the lyrics were already English (translation came back
         * identical): the pill shows green instead of the active accent —
         * there was nothing to translate, and it must never read as a failure.
         */
        val translationAlreadyEnglish: Boolean = false,
        val isTranslating: Boolean = false,
        /** Last translation attempt failed (offline/provider); originals stayed up. */
        val translationFailed: Boolean = false,
    ) {
        val showRetry: Boolean
            get() = errorMessage != null ||
                (trackId.isNotBlank() && !isLoading && mode == LyricsMode.Unavailable)
    }

    private val _state = MutableStateFlow(LyricsUiState())
    val state: StateFlow<LyricsUiState> = _state.asStateFlow()

    private var job: Job? = null
    private var translateJob: Job? = null

    /** Fetch lyrics for [track] once. Safe to call on every reveal. */
    fun ensureLyrics(track: Track) {
        val id = track.id
        if (id.isBlank()) return
        val current = _state.value
        // Already loading, or already resolved (including "unavailable") —
        // do not re-fetch. An error state re-fetches on the next reveal.
        if (current.trackId == id && (current.isLoading || current.errorMessage == null)) return
        job?.cancel()
        _state.value = LyricsUiState(trackId = id, isLoading = true)
        job = viewModelScope.launch {
            // OFFLINE-FIRST: a saved lyrics row answers instantly with no
            // network — this is what makes downloaded songs show lyrics when
            // the phone server is out of reach. Dead-end results are never
            // cached (an empty cache here always means "not saved yet").
            val cached = lyricsStore.get(track.id)
            if (cached != null) {
                // Downgrade implausible cached timings too: a bad synced
                // entry saved by an older build must not keep highlighting
                // lines tens of seconds away from the audio.
                val effective = cached.withPlausibleSync(track.durationMs)
                _state.value = LyricsUiState(
                    trackId = id,
                    mode = effective.mode,
                    source = effective.source,
                    lines = effective.lines,
                )
                return@launch
            }
            musicRepository.fetchLyrics(track)
                .onSuccess { lyrics ->
                    val effective = lyrics.withPlausibleSync(track.durationMs)
                    _state.value = LyricsUiState(
                        trackId = id,
                        mode = effective.mode,
                        source = effective.source,
                        lines = effective.lines,
                    )
                    // "Everywhere" mode additionally caches on open, so a
                    // song the user streams (and once views the lyrics for)
                    // keeps them available offline afterwards.
                    val saveMode = preferencesRepository.lyricsDownloadModeFlow.first()
                    if (saveMode >= com.wearsic.app.data.WearsicPreferencesRepository.LYRICS_MODE_ALWAYS) {
                        lyricsStore.save(track, effective)
                    }
                }
                .onFailure { err ->
                    _state.value = LyricsUiState(
                        trackId = id,
                        errorMessage = err.displayMessage("Could not load lyrics"),
                        isOffline = err.isOfflineFailure,
                    )
                }
        }
    }

    /**
     * English-toggle: translates the current lines INTO ENGLISH (the
     * feature's one target — mixed/foreign lyrics become readable, English
     * lines pass through) and shows each translation UNDER its original
     * line. Tapping again hides the translations. Any failure keeps the
     * originals on screen untouched.
     */
    fun toggleEnglishTranslation() {
        val state = _state.value
        if (state.isTranslating) return
        if (state.translationLines != null) {
            _state.value = state.copy(
                translationLines = null,
                translationTarget = null,
                translationAlreadyEnglish = false,
                translationFailed = false,
            )
            return
        }
        val sourceLines = state.lines
        if (sourceLines.isEmpty()) return
        val forTrack = state.trackId
        _state.value = state.copy(
            isTranslating = true,
            translationFailed = false,
            translationAlreadyEnglish = false,
        )
        translateJob?.cancel()
        translateJob = viewModelScope.launch {
            musicRepository.translateLyrics(sourceLines.map { it.text }, "en")
                .onSuccess { translated ->
                    if (_state.value.trackId != forTrack) return@onSuccess
                    _state.value = if (translated.size == sourceLines.size) {
                        // Identical back = the lyrics were already English
                        // (server short-circuits those chunks): green pill,
                        // no duplicate lines under the originals.
                        val alreadyEnglish = translated.indices.all { i ->
                            translated[i].trim().equals(sourceLines[i].text.trim(), ignoreCase = true)
                        }
                        _state.value.copy(
                            translationLines = translated,
                            translationTarget = "en",
                            translationAlreadyEnglish = alreadyEnglish,
                            isTranslating = false,
                        )
                    } else {
                        _state.value.copy(isTranslating = false, translationFailed = true)
                    }
                }
                .onFailure {
                    if (_state.value.trackId != forTrack) return@onFailure
                    _state.value = _state.value.copy(isTranslating = false, translationFailed = true)
                }
        }
    }

    /** Retry after an error (or an "unavailable" dead-end). */
    fun retry(track: Track) {
        job?.cancel()
        _state.value = LyricsUiState()
        ensureLyrics(track)
    }

    /** Drop stale results when the track changes (called by the player). */
    fun invalidateIfStale(trackId: String) {
        if (_state.value.trackId != trackId) {
            _state.value = LyricsUiState()
        }
    }
}
