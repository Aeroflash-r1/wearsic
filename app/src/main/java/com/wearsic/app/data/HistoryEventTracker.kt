package com.wearsic.app.data

import com.wearsic.app.model.PlaybackUiState
import kotlin.math.abs

/** One real listening event to report to the server. */
sealed interface HistoryEvent {
    val videoId: String

    data class Start(override val videoId: String, val lengthSec: Int) : HistoryEvent
    data class Progress(
        override val videoId: String,
        val positionSec: Double,
        val state: String,
    ) : HistoryEvent
    data class End(
        override val videoId: String,
        val positionSec: Double,
        val reason: String,
    ) : HistoryEvent
}

/**
 * Turns the player's state stream into the minimum set of REAL events the
 * server needs: start on a new song, progress every [progressIntervalMs] of
 * playback (and immediately on pause/seek), end on completion or track
 * change. Pure Kotlin (no Android, no clock): unit-tested with a fake clock.
 *
 * Positions come from Media3 through [PlaybackUiState]; nothing here invents
 * playback that did not happen.
 */
class HistoryEventTracker(
    // 30s, not 15s: halves the progress posts (and the queue-file rewrites
    // behind them) for no loss — start/end still report immediately, and
    // YouTube's own watchtime cadence is coarser than this.
    private val progressIntervalMs: Long = 30_000,
    private val seekThresholdMs: Long = 3_000,
    private val completionSlackMs: Long = 2_000,
) {
    private var currentId: String? = null
    private var lastEndedId: String? = null
    private var lastPositionMs = 0L
    private var lastStateAtMs = 0L
    private var lastSentAtMs = 0L
    private var lastPlaying = false
    private var lastDurationMs = 0L

    fun onState(state: PlaybackUiState, nowMs: Long): List<HistoryEvent> {
        val events = ArrayList<HistoryEvent>(2)
        val id = state.currentTrack.id
        val pos = state.currentPositionMs.coerceAtLeast(0L)
        val dur = state.durationMs.coerceAtLeast(0L)

        if (id != currentId) {
            currentId?.let { prev ->
                events += HistoryEvent.End(prev, lastPositionMs / 1000.0, endReason())
            }
            currentId = id.takeIf { it.isNotBlank() }
            lastPositionMs = pos
            lastDurationMs = dur
            lastStateAtMs = nowMs
            lastSentAtMs = nowMs
            lastPlaying = state.isPlaying
            if (currentId != null && currentId != lastEndedId) {
                events += HistoryEvent.Start(currentId!!, (dur / 1000).toInt())
            }
            return events
        }

        val cur = currentId ?: run {
            lastPositionMs = pos
            lastDurationMs = dur
            lastStateAtMs = nowMs
            lastPlaying = state.isPlaying
            return events
        }

        // A forward jump only counts as a seek when it outruns wall time:
        // the player emits sparse position ticks, so 5s of media after 5s
        // of wall clock is normal playback, while 90s after 2s is a seek.
        val elapsedMs = (nowMs - lastStateAtMs).coerceAtLeast(0L)
        val seek = if (pos >= lastPositionMs) {
            pos - lastPositionMs > elapsedMs * 3 / 2 + seekThresholdMs
        } else {
            abs(pos - lastPositionMs) > seekThresholdMs
        }
        when {
            state.isPlaying -> {
                if (seek || nowMs - lastSentAtMs >= progressIntervalMs) {
                    events += HistoryEvent.Progress(cur, pos / 1000.0, "playing")
                    lastSentAtMs = nowMs
                }
            }
            lastPlaying || seek -> {
                // Just paused/buffering, or a seek while paused.
                val stateName = if (state.isBuffering) "buffering" else "paused"
                events += HistoryEvent.Progress(cur, pos / 1000.0, stateName)
                lastSentAtMs = nowMs
            }
        }

        // Completion ends the session; the next state only starts a new one
        // if the song actually restarts (position leaves the end).
        if (dur > 0 && pos >= dur - completionSlackMs && lastPlaying) {
            events += HistoryEvent.End(cur, pos / 1000.0, "completed")
            currentId = null
            lastEndedId = cur
        }

        lastPositionMs = pos
        lastDurationMs = dur
        lastStateAtMs = nowMs
        lastPlaying = state.isPlaying
        return events
    }

    private fun endReason(): String =
        if (lastDurationMs > 0 && lastPositionMs >= lastDurationMs - completionSlackMs) {
            "completed"
        } else {
            "skipped"
        }
}
