package com.wearsic.app.data

import com.wearsic.app.model.PlaybackUiState
import com.wearsic.app.model.Track
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real-position event tracking for listening history: no invented playback. */
class HistoryEventTrackerTest {

    private fun state(
        id: String,
        positionMs: Long,
        durationMs: Long = 200_000,
        playing: Boolean = true,
    ) = PlaybackUiState(
        currentTrack = Track(id = id, title = "song $id"),
        isPlaying = playing,
        currentPositionMs = positionMs,
        durationMs = durationMs,
    )

    @Test
    fun `new track starts once and periodic progress follows the interval`() {
        val t = HistoryEventTracker(progressIntervalMs = 15_000)
        val first = t.onState(state("a", 0), nowMs = 0)
        assertEquals(listOf(HistoryEvent.Start("a", 200)), first)
        assertTrue(t.onState(state("a", 5_000), nowMs = 5_000).isEmpty())
        val due = t.onState(state("a", 16_000), nowMs = 16_000)
        assertEquals(listOf(HistoryEvent.Progress("a", 16.0, "playing")), due)
        // Duplicate snapshots of the same state produce no duplicate start.
        assertTrue(t.onState(state("a", 16_000), nowMs = 16_500).isEmpty())
    }

    @Test
    fun `seek emits immediately and is not mistaken for played time`() {
        val t = HistoryEventTracker(progressIntervalMs = 15_000)
        t.onState(state("a", 0), nowMs = 0)
        val seek = t.onState(state("a", 90_000), nowMs = 2_000)
        assertEquals(listOf(HistoryEvent.Progress("a", 90.0, "playing")), seek)
    }

    @Test
    fun `seek back emits immediately too`() {
        val t = HistoryEventTracker(progressIntervalMs = 15_000)
        t.onState(state("a", 0), nowMs = 0)
        t.onState(state("a", 60_000), nowMs = 1_000)
        val back = t.onState(state("a", 10_000), nowMs = 2_000)
        assertEquals(listOf(HistoryEvent.Progress("a", 10.0, "playing")), back)
    }

    @Test
    fun `pause emits once and playback resumes without a new start`() {
        val t = HistoryEventTracker(progressIntervalMs = 15_000)
        t.onState(state("a", 0), nowMs = 0)
        val paused = t.onState(state("a", 8_000, playing = false), nowMs = 9_000)
        assertEquals(listOf(HistoryEvent.Progress("a", 8.0, "paused")), paused)
        assertTrue(t.onState(state("a", 8_000, playing = false), nowMs = 10_000).isEmpty())
        // Resume is an anchor, not an event (the spec asks for progress on
        // pause/seek/skip). The next interval progress still arrives.
        val resumed = t.onState(state("a", 12_000), nowMs = 13_000)
        assertTrue(resumed.none { it is HistoryEvent.Start })
        val later = t.onState(state("a", 20_000), nowMs = 29_000)
        assertEquals(listOf(HistoryEvent.Progress("a", 20.0, "playing")), later)
    }

    @Test
    fun `track change ends the previous song as skipped and starts the next`() {
        val t = HistoryEventTracker()
        t.onState(state("a", 0), nowMs = 0)
        t.onState(state("a", 30_000), nowMs = 31_000)
        val events = t.onState(state("b", 0, durationMs = 100_000), nowMs = 32_000)
        assertEquals(
            listOf(HistoryEvent.End("a", 30.0, "skipped"), HistoryEvent.Start("b", 100)),
            events,
        )
    }

    @Test
    fun `completion ends the song once and does not restart on the end snapshot`() {
        val t = HistoryEventTracker()
        t.onState(state("a", 0, durationMs = 100_000), nowMs = 0)
        t.onState(state("a", 60_000, durationMs = 100_000), nowMs = 60_000)
        val end = t.onState(state("a", 100_000, durationMs = 100_000, playing = false), nowMs = 100_000)
        assertTrue(end.any { it is HistoryEvent.End && it.reason == "completed" })
        // ExoPlayer keeps emitting the final position: no phantom replay.
        assertTrue(t.onState(state("a", 100_000, durationMs = 100_000, playing = false), nowMs = 101_000).isEmpty())
    }

    @Test
    fun `blank track stops the session`() {
        val t = HistoryEventTracker()
        t.onState(state("a", 0), nowMs = 0)
        t.onState(state("a", 40_000), nowMs = 41_000)
        val stopped = t.onState(state("", 0, playing = false), nowMs = 42_000)
        assertEquals(listOf(HistoryEvent.End("a", 40.0, "skipped")), stopped)
    }

    @Test
    fun `queue persists events in order and retries the head only`() {
        val file = File(Files.createTempDirectory("watch-history").toFile(), "events.jsonl")
        val q1 = HistoryEventQueue(file, cap = 10)
        q1.enqueue(
            listOf(
                HistoryEvent.Start("a", 100),
                HistoryEvent.Progress("a", 20.0, "playing"),
                HistoryEvent.End("a", 20.0, "skipped"),
            ),
            nowMs = 1_000,
        )
        val head = q1.peek(1_000)!!
        assertEquals("start", head.kind)
        q1.retry(head.id, atMs = 60_000)
        assertNull("head backs off; later events must not overtake it", q1.peek(1_000))
        val q2 = HistoryEventQueue(file, cap = 10) // restart
        assertEquals(3, q2.size())
        assertEquals("start", q2.peek(60_000)?.kind)
        q2.remove(head.id)
        assertEquals("progress", q2.peek(60_000)?.kind)
    }

    @Test
    fun `queue is capped`() {
        val file = File(Files.createTempDirectory("watch-history").toFile(), "events.jsonl")
        val q = HistoryEventQueue(file, cap = 3)
        repeat(5) { i -> q.enqueue(listOf(HistoryEvent.Progress("v$i", i.toDouble(), "playing")), nowMs = 1_000) }
        assertEquals(3, q.size())
    }
}
