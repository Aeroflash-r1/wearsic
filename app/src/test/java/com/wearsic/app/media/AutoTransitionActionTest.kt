package com.wearsic.app.media

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Auto-transition policy: when a track ends and the player advances on its
 * own (MEDIA_ITEM_TRANSITION_REASON_AUTO), the FINISHED track stays in the
 * queue — Previous must keep working. The only decision is whether the
 * transition hid a truncated stream that deserves one replay attempt.
 */
class AutoTransitionActionTest {

    private fun decision(
        prevDurMs: Long,
        prevPosMs: Long,
        prevId: String = "track",
        retried: MutableSet<String> = mutableSetOf(),
    ) = autoTransitionAction(prevDurMs, prevPosMs, prevId, retried)

    @Test
    fun `genuine finish near full duration passes and keeps the song in queue`() {
        // A 3:40 track that ended with ~5s left — a real end, not a
        // truncation. The next song plays; nothing is removed/retried.
        assertEquals(AutoTransitionAction.PASS, decision(220_000L, 215_000L))
    }

    @Test
    fun `short tracks pass regardless of position`() {
        // Sub-30s items are too noisy to judge truncation by position.
        assertEquals(AutoTransitionAction.PASS, decision(20_000L, 5_000L))
        assertEquals(AutoTransitionAction.PASS, decision(30_000L, 0L))
    }

    @Test
    fun `truncated stream is retried exactly once`() {
        val retried = mutableSetOf<String>()
        // A 3:40 track that ended at 0:55 is clearly truncated (CDN cut it
        // short) — one replay attempt.
        assertEquals(AutoTransitionAction.RETRY_ONCE, decision(220_000L, 55_000L, "a", retried))
        // Same track truncating again: already retried once, let it advance.
        assertEquals(AutoTransitionAction.PASS, decision(220_000L, 40_000L, "a", retried))
        // A DIFFERENT track may still get its one retry.
        assertEquals(AutoTransitionAction.RETRY_ONCE, decision(200_000L, 30_000L, "b", retried))
    }
}
