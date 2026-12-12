package com.wearsic.app.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class StatsCalculatorTest {

    private val zone: ZoneId = ZoneId.of("UTC")

    private fun ms(iso: String): Long = Instant.parse(iso).toEpochMilli()

    private fun event(
        title: String,
        artist: String,
        atIso: String,
        durationMs: Long = 200_000L,
        artworkUrl: String = "",
    ) =
        PlayEventInput(
            trackId = "id-$title-$atIso",
            title = title,
            artist = artist,
            durationMs = durationMs,
            playedAtMillis = ms(atIso),
            artworkUrl = artworkUrl,
        )

    // 2026-12-11 is a Friday. Week = Mon 2026-12-07 .. Sun 2026-12-13.
    private val now = ms("2026-12-11T20:00:00Z")

    @Test
    fun `weekly digest splits this week from last week`() {
        val events = listOf(
            event("A", "Queen", "2026-12-07T10:00:00Z"), // Mon this week
            event("B", "Queen", "2026-12-09T10:00:00Z"),
            event("C", "ABBA", "2026-12-11T09:00:00Z"), // today
            event("D", "Queen", "2026-12-04T10:00:00Z"), // last week (Fri)
            event("E", "ABBA", "2026-12-01T10:00:00Z"), // last week (Tue)
        )
        val stats = StatsCalculator.compute(events, now, zone)
        assertEquals(5L, stats.totalPlays)
        assertEquals(3, stats.playsThisWeek)
        assertEquals(2, stats.playsLastWeek)
        assertEquals(1, stats.weekDelta)
        assertEquals("Queen", stats.topArtistThisWeek)
        assertEquals(10.0, stats.minutesThisWeek, 0.001)
        assertEquals("Queen", stats.topArtists.firstOrNull()?.artist)
        assertEquals(3, stats.topArtists.firstOrNull()?.plays)
        assertEquals(3, stats.activeDaysThisWeek)
        // Last 7 days: Dec 5..11 → plays on 7th,9th,11th.
        assertEquals(listOf(0, 0, 1, 0, 1, 0, 1), stats.last7Days.map { it.plays })
        assertTrue(stats.last7Days.last().isToday)
    }

    @Test
    fun `streak counts consecutive days ending today or yesterday`() {
        val events = listOf(
            event("A", "X", "2026-12-11T08:00:00Z"),
            event("B", "X", "2026-12-10T08:00:00Z"),
            event("C", "X", "2026-12-09T08:00:00Z"),
            event("D", "X", "2026-12-05T08:00:00Z"),
        )
        assertEquals(3, StatsCalculator.compute(events, now, zone).streakDays)
        // No play today: streak ending yesterday (Dec 10, 9) still counts.
        assertEquals(2, StatsCalculator.compute(events.drop(1), now, zone).streakDays)
    }

    @Test
    fun `empty history yields the empty state`() {
        val stats = StatsCalculator.compute(emptyList(), now, zone)
        assertEquals(0L, stats.totalPlays)
        assertTrue(!stats.hasAnyPlays)
        assertNull(stats.topArtistThisWeek)
        assertEquals(emptyList<DayPlayCount>(), stats.last7Days)
    }

    @Test
    fun `total override wins over the capped recent window`() {
        val events = listOf(event("A", "X", "2026-12-11T08:00:00Z"))
        val stats = StatsCalculator.compute(events, now, zone, totalPlaysOverride = 12_345L)
        assertEquals(12_345L, stats.totalPlays)
        assertEquals(1, stats.playsThisWeek)
    }

    @Test
    fun `top song artwork and id come from its latest event`() {
        val events = listOf(
            event("A", "Queen", "2026-12-09T10:00:00Z", artworkUrl = "http://img/old.jpg"),
            event("B", "ABBA", "2026-12-10T10:00:00Z", artworkUrl = "http://img/b.jpg"),
            event("A", "Queen", "2026-12-11T10:00:00Z", artworkUrl = "http://img/new.jpg"),
        )
        val stats = StatsCalculator.compute(events, now, zone)
        assertEquals("A", stats.topSongTitle)
        assertEquals(2, stats.topSongPlays)
        assertEquals("http://img/new.jpg", stats.topSongArtworkUrl)
        assertEquals("id-A-2026-12-11T10:00:00Z", stats.topSongTrackId)
    }

    @Test
    fun `formatMinutes renders digest-friendly values`() {
        assertEquals("<1 min", StatsCalculator.formatMinutes(0.4))
        assertEquals("45 min", StatsCalculator.formatMinutes(45.2))
        assertEquals("2.4 hrs", StatsCalculator.formatMinutes(144.0))
        assertEquals("25 hrs", StatsCalculator.formatMinutes(1500.0))
    }
}
