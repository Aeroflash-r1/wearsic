package com.wearsic.app.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wearsic.app.data.db.WearsicDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import kotlin.math.roundToInt

/** Minimal play-event shape the stats maths needs (entity or fake). */
data class PlayEventInput(
    val trackId: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val playedAtMillis: Long,
    val artworkUrl: String = "",
)

data class DayPlayCount(
    val label: String,
    val plays: Int,
    val isToday: Boolean,
)

data class ArtistPlayCount(
    val artist: String,
    val plays: Int,
)

data class StatsUiState(
    val totalPlays: Long = 0,
    val playsThisWeek: Int = 0,
    val playsLastWeek: Int = 0,
    /** playsThisWeek − playsLastWeek (signed). */
    val weekDelta: Int = 0,
    /** Estimated listening this week: sum of played track durations. */
    val minutesThisWeek: Double = 0.0,
    /** Estimated all-time listening from the same durations. */
    val minutesAllTime: Double = 0.0,
    val topArtistThisWeek: String? = null,
    val topArtists: List<ArtistPlayCount> = emptyList(),
    val topSongTitle: String? = null,
    val topSongArtist: String? = null,
    val topSongPlays: Int = 0,
    val topSongTrackId: String? = null,
    /** Artwork for the most-played card (latest matching event; may be ""). */
    val topSongArtworkUrl: String = "",
    val last7Days: List<DayPlayCount> = emptyList(),
    /** Distinct days with ≥1 play in the current Mon–today week. */
    val activeDaysThisWeek: Int = 0,
    /** Consecutive days with ≥1 play ending today (or yesterday). */
    val streakDays: Int = 0,
    val hasAnyPlays: Boolean = false,
)

/**
 * Pure weekly-digest maths over play events. Weeks run Monday→Sunday
 * (ISO), matching how people read a "week in music". The last-7-days
 * chart is the rolling window ending today.
 */
object StatsCalculator {

    fun compute(
        events: List<PlayEventInput>,
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        totalPlaysOverride: Long? = null,
    ): StatsUiState {
        if (events.isEmpty()) return StatsUiState(totalPlays = totalPlaysOverride ?: 0)
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val weekStart = today.minusDays((today.dayOfWeek.value - DayOfWeek.MONDAY.value).toLong())
        val weekStartMs = weekStart.atStartOfDay(zone).toInstant().toEpochMilli()
        val lastWeekStartMs = weekStart.minusDays(7).atStartOfDay(zone).toInstant().toEpochMilli()

        fun inRange(from: Long, until: Long) = events.filter { it.playedAtMillis in from until until }
        val thisWeek = inRange(weekStartMs, Long.MAX_VALUE)
        val lastWeekCount = inRange(lastWeekStartMs, weekStartMs).size

        val byArtist = events.groupingBy { it.artist.trim() }.eachCount()
        val byArtistWeek = thisWeek.groupingBy { it.artist.trim() }.eachCount()
        val bySong = events.groupingBy { it.title.trim() to it.artist.trim() }.eachCount()
        val topSong = bySong.maxByOrNull { it.value }
        // Latest event for the top song supplies its id + artwork for the card.
        val topEvent = topSong?.let { (key, _) ->
            events.filter { it.title.trim() == key.first && it.artist.trim() == key.second }
                .maxByOrNull { it.playedAtMillis }
        }

        val days = (6 downTo 0).map { daysAgo ->
            val date = today.minusDays(daysAgo.toLong())
            val from = date.atStartOfDay(zone).toInstant().toEpochMilli()
            val until = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            DayPlayCount(
                label = date.dayOfWeek.getDisplayName(java.time.format.TextStyle.NARROW, java.util.Locale.getDefault()),
                plays = events.count { it.playedAtMillis in from until until },
                isToday = daysAgo == 0,
            )
        }

        val activeDays = thisWeek
            .map { Instant.ofEpochMilli(it.playedAtMillis).atZone(zone).toLocalDate() }
            .toSet()
            .size

        val playedDates = events
            .map { Instant.ofEpochMilli(it.playedAtMillis).atZone(zone).toLocalDate() }
            .toSet()
        var streak = 0
        var cursor = if (today in playedDates) today else today.minusDays(1)
        while (cursor in playedDates) {
            streak++
            cursor = cursor.minusDays(1)
        }

        return StatsUiState(
            totalPlays = totalPlaysOverride ?: events.size.toLong(),
            playsThisWeek = thisWeek.size,
            playsLastWeek = lastWeekCount,
            weekDelta = thisWeek.size - lastWeekCount,
            minutesThisWeek = thisWeek.sumOf { it.durationMs } / 60_000.0,
            minutesAllTime = events.sumOf { it.durationMs } / 60_000.0,
            topArtistThisWeek = byArtistWeek.maxByOrNull { it.value }?.key,
            topArtists = byArtist.entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key.lowercase() })
                .take(5)
                .map { ArtistPlayCount(it.key, it.value) },
            topSongTitle = topSong?.key?.first,
            topSongArtist = topSong?.key?.second,
            topSongPlays = topSong?.value ?: 0,
            topSongTrackId = topEvent?.trackId,
            topSongArtworkUrl = topEvent?.artworkUrl.orEmpty(),
            last7Days = days,
            activeDaysThisWeek = activeDays,
            streakDays = streak,
            hasAnyPlays = true,
        )
    }

    /** "2.4 hrs" / "45 min" digest formatting. */
    fun formatMinutes(minutes: Double): String = when {
        minutes < 1.0 -> "<1 min"
        minutes < 60.0 -> "${minutes.roundToInt()} min"
        else -> {
            val hours = minutes / 60.0
            if (hours < 10) String.format(java.util.Locale.US, "%.1f hrs", hours)
            else "${hours.roundToInt()} hrs"
        }
    }
}
