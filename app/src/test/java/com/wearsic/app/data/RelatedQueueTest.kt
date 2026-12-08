package com.wearsic.app.data

import com.wearsic.app.model.Track
import org.junit.Assert.assertEquals
import org.junit.Test

class RelatedQueueTest {

    private fun track(id: String, title: String, artist: String = "Artist") =
        Track(id = id, title = title, artist = artist)

    private val seed = track("seed", "Meaningless Love", "1nonly")

    @Test
    fun `removes the seed and repeats of the same id`() {
        val queue = relatedQueueFor(
            seed,
            listOf(track("seed", "Meaningless Love"), track("a", "Other Song"), track("a", "Other Song")),
        )
        assertEquals(listOf("a"), queue.map { it.id })
    }

    @Test
    fun `same title from another artist or uploader is dropped`() {
        val queue = relatedQueueFor(
            seed,
            listOf(
                track("dup1", "Meaningless Love", "Some Cover Artist"),
                track("dup2", "meaningless love", "Another Uploader"),
                track("real", "A Different Song", "Someone"),
            ),
        )
        assertEquals(listOf("real"), queue.map { it.id })
    }

    @Test
    fun `variant suffixes normalize to the same song`() {
        val queue = relatedQueueFor(
            seed,
            listOf(
                track("slowed", "Meaningless Love (Slowed + Reverb)"),
                track("sped", "Meaningless Love [Sped Up]"),
                track("dash", "Meaningless Love - Slowed"),
                track("feat", "Meaningless Love feat. Someone"),
            ),
        )
        assertEquals(emptyList<String>(), queue.map { it.id })
    }

    @Test
    fun `distinct titles survive in order and the limit is respected`() {
        val related = (1..20).map { track("id$it", "Song $it") }
        val queue = relatedQueueFor(seed, related, limit = 5)
        assertEquals((1..5).map { "id$it" }, queue.map { it.id })
    }

    @Test
    fun `blank ids are skipped`() {
        val queue = relatedQueueFor(seed, listOf(track("", "No Id"), track("ok", "Fine")))
        assertEquals(listOf("ok"), queue.map { it.id })
    }
}
