package com.wearsic.server

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * LIVE album-search ranking — the gate the ranking workflow trusts:
 *
 *   WEARSIC_LIVE_SMOKE=1 ./gradlew :wearsic-server:test \
 *       --tests "com.wearsic.server.LiveAlbumSearchRankingTest"
 *
 * YouTube's bare song-title album search returns same-named auto-singles
 * by random publishers above the canonical release ("Starboy" by
 * "Starboy" outranks The Weeknd's album). The ranker must lift the
 * canonical artist's album to the top.
 *
 * Skipped unless WEARSIC_LIVE_SMOKE=1 (talks to YouTube), mirroring
 * [LiveExtractorSmokeTest]'s gate.
 */
class LiveAlbumSearchRankingTest {

    @Test
    fun `Starboy search leads with The Weeknd's album`() = runBlocking {
        assumeTrue(System.getenv("WEARSIC_LIVE_SMOKE") == "1", "live smoke disabled")

        val gateway = YoutubeGateway()
        val albums = gateway.searchAlbums("Starboy")

        assertTrue(albums.isNotEmpty(), "expected live album results for Starboy")
        val top = albums.first()
        assertEquals("starboy", top.name.lowercase(), "top result should be the Starboy album")
        assertEquals("the weeknd", top.uploader.lowercase(), "canonical album must lead, not a same-named namesake")

        // The lookalike page may still be present — but never above the real album.
        val lookalikeIndex = albums.indexOfFirst { it.uploader.lowercase() == "starboy" }
        assertTrue(lookalikeIndex == -1 || lookalikeIndex > 0, "lookalike 'Starboy' uploader must not outrank The Weeknd")
    }
}
