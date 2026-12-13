package com.wearsic.server

import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * Hedged lean resolve: the primary client keeps its head start, but a
 * primary that has not answered within the hedge delay no longer parks
 * the tap — the fallback clients start racing and the first success wins.
 */
class StreamResolveHedgeTest {

    private val gateway = YoutubeGateway()

    private fun audio(url: String, client: String) =
        YoutubeGateway.LeanAudio(url = url, mimeType = "audio/mp4", bitrateKbps = 128, itag = 140, client = client)

    @Test
    fun `slow primary is hedged and the fast secondary wins`() {
        val primary = listOf(audio("https://cdn/primary", "VISIONOS"))
        val secondary = listOf(audio("https://cdn/secondary", "IOS"))
        val primaryCancelled = AtomicBoolean(false)
        var result: List<YoutubeGateway.LeanAudio>? = null
        val elapsed = measureTimeMillis {
            result = runBlocking {
                gateway.resolveHedged(
                    hedgeDelayMs = 100,
                    primary = {
                        try {
                            delay(60_000)
                            primary
                        } finally {
                            primaryCancelled.set(true)
                        }
                    },
                    secondary = { secondary },
                )
            }
        }
        assertEquals(secondary, result)
        assertTrue(elapsed < 3_000, "hedged resolve took ${elapsed}ms (primary's 60s delay was not waited out)")
        // The loser is actively cancelled (finally runs via CancellationException),
        // not abandoned to run to completion alongside the winner.
        assertTrue(primaryCancelled.get(), "losing primary was not cancelled")
    }

    @Test
    fun `fast primary wins and secondary never launches`() {
        val primary = listOf(audio("https://cdn/primary", "VISIONOS"))
        var secondaryCalled = false
        val result = runBlocking {
            gateway.resolveHedged(
                hedgeDelayMs = 1_000,
                primary = { primary },
                secondary = { secondaryCalled = true; listOf(audio("https://cdn/secondary", "IOS")) },
            )
        }
        assertEquals(primary, result)
        assertTrue(!secondaryCalled)
    }

    @Test
    fun `fast primary miss falls through to secondary`() {
        val secondary = listOf(audio("https://cdn/secondary", "IOS"))
        val result = runBlocking {
            gateway.resolveHedged(
                hedgeDelayMs = 1_000,
                primary = { null },
                secondary = { secondary },
            )
        }
        assertEquals(secondary, result)
    }

    @Test
    fun `both missing resolves to null without waiting out the slow primary`() {
        var result: List<YoutubeGateway.LeanAudio>? = listOf(audio("https://cdn/x", "IOS"))
        val elapsed = measureTimeMillis {
            result = runBlocking {
                gateway.resolveHedged(
                    hedgeDelayMs = 100,
                    primary = { delay(800); null },
                    secondary = { null },
                )
            }
        }
        assertNull(result)
        assertTrue(elapsed < 3_000, "both-miss resolve took ${elapsed}ms")
    }
}
