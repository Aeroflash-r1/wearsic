package com.wearsic.server

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins the expire-aware stream-cache TTL: googlevideo URLs carry their own
 * `expire=<unix-seconds>` (~6h), and caching to just before it (with a
 * safety margin and a hard cap) cuts re-extractions ~5x vs the flat 1-hour
 * TTL while the proxy's 403/404/410 self-heal covers early revocation.
 */
class StreamCacheExpiryTest {

    private val now = 1_700_000_000_000L
    private val nowSec = now / 1000

    private fun url(expireSec: Long) =
        "https://redirector.googlevideo.com/videoplayback?expire=$expireSec&id=abc&itag=140"

    @Test
    fun `missing expire falls back to the one hour TTL`() {
        assertEquals(
            now + YoutubeGateway.STREAM_CACHE_TTL_MILLIS,
            YoutubeGateway.streamCacheExpiryMillis("https://cdn.example/x?itag=140", now),
        )
    }

    @Test
    fun `malformed expire falls back to the one hour TTL`() {
        assertEquals(
            now + YoutubeGateway.STREAM_CACHE_TTL_MILLIS,
            YoutubeGateway.streamCacheExpiryMillis("https://cdn.example/x?expire=abc&itag=140", now),
        )
    }

    @Test
    fun `expire four hours out caches until ten minutes before it`() {
        val expire = nowSec + 4 * 3600
        assertEquals(
            expire * 1000 - YoutubeGateway.STREAM_EXPIRY_SAFETY_MILLIS,
            YoutubeGateway.streamCacheExpiryMillis(url(expire), now),
        )
    }

    @Test
    fun `expire ten hours out is capped at five hours`() {
        val expire = nowSec + 10 * 3600
        assertEquals(
            now + YoutubeGateway.STREAM_CACHE_MAX_TTL_MILLIS,
            YoutubeGateway.streamCacheExpiryMillis(url(expire), now),
        )
    }

    @Test
    fun `already expired URL caches for zero time`() {
        val expire = nowSec - 3600
        assertEquals(now, YoutubeGateway.streamCacheExpiryMillis(url(expire), now))
    }
}
