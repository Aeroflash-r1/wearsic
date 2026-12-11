package com.wearsic.app.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wearsic.app.data.db.WearsicDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Listening statistics from the play-event history (see PlayEventEntity).
 * Recomputes whenever new plays land; [refresh] re-anchors the week
 * boundaries when the screen is opened on a later day.
 */
class StatsViewModel(application: Application) : AndroidViewModel(application) {

    private val playEventDao = WearsicDatabase.getInstance(application).playEventDao()

    private val _state = MutableStateFlow(StatsUiState())
    val state: StateFlow<StatsUiState> = _state.asStateFlow()

    private var lastEvents: List<PlayEventInput> = emptyList()

    init {
        viewModelScope.launch {
            playEventDao.observeRecent().collect { entities ->
                lastEvents = entities.map { event ->
                    PlayEventInput(
                        trackId = event.trackId,
                        title = event.title,
                        artist = event.artist,
                        durationMs = event.durationMs,
                        playedAtMillis = event.playedAt,
                    )
                }
                recompute()
            }
        }
    }

    /** Recompute against "now" (called when the screen appears). */
    fun refresh() {
        recompute()
    }

    private fun recompute() {
        viewModelScope.launch {
            val total = runCatching { playEventDao.countAll() }.getOrNull()
                ?: lastEvents.size.toLong()
            _state.value = StatsCalculator.compute(
                events = lastEvents,
                nowMillis = System.currentTimeMillis(),
                totalPlaysOverride = total,
            )
        }
    }
}
