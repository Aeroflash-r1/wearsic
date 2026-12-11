package com.wearsic.server

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins the NewPipe slot split: metadata scrapes can never take the
 * reserved foreground slots, and a third metadata caller waits instead of
 * squeezing in — the contention shape that used to queue a tap behind a
 * recommendations fan-out. Slots are process-wide, so every acquired slot
 * is released in `finally` even on assertion failure.
 */
class NewPipeConcurrencyTest {

    private suspend fun <T> withForeground(block: suspend () -> T): T {
        NewPipeConcurrency.foregroundContext.set(true)
        try {
            return block()
        } finally {
            NewPipeConcurrency.foregroundContext.remove()
        }
    }

    @Test
    fun `metadata cannot take foreground slots and waits at capacity`() = runBlocking {
        val held = mutableListOf<NewPipeConcurrency.Slot>()
        try {
            // Occupy both metadata slots as ordinary metadata work.
            repeat(NewPipeConcurrency.MAX_CONCURRENT - NewPipeConcurrency.FOREGROUND_SLOTS) {
                held += NewPipeConcurrency.acquire()
            }
            assertEquals(NewPipeConcurrency.Slot.METADATA, held[0])

            // Foreground still draws from its reserved pool immediately.
            val fg = withForeground { NewPipeConcurrency.acquire() }
            held += fg
            assertEquals(NewPipeConcurrency.Slot.FOREGROUND, fg)

            // A third metadata caller must WAIT (nothing free for it), not
            // steal a foreground slot.
            val blocked = withTimeoutOrNull(250) { NewPipeConcurrency.acquire() }
            assertNull(blocked, "metadata acquire must block at capacity")

            // Freeing one metadata slot lets the waiter in — as metadata.
            NewPipeConcurrency.release(held.removeAt(0))
            val third = withTimeoutOrNull(1_000) { NewPipeConcurrency.acquire() }
            assertEquals(NewPipeConcurrency.Slot.METADATA, third)
            held += third!!
        } finally {
            held.forEach { NewPipeConcurrency.release(it) }
        }
    }

    @Test
    fun `foreground borrows a metadata slot only when its own pool is full`() = runBlocking {
        val held = mutableListOf<NewPipeConcurrency.Slot>()
        try {
            repeat(NewPipeConcurrency.FOREGROUND_SLOTS) {
                held += withForeground { NewPipeConcurrency.acquire() }
            }
            assertTrue(held.all { it == NewPipeConcurrency.Slot.FOREGROUND })
            // Own pool exhausted: borrow, don't block.
            val borrowed = withTimeoutOrNull(1_000) {
                withForeground { NewPipeConcurrency.acquire() }
            }
            assertEquals(NewPipeConcurrency.Slot.METADATA, borrowed)
            held += borrowed!!
        } finally {
            held.forEach { NewPipeConcurrency.release(it) }
        }
    }
}
