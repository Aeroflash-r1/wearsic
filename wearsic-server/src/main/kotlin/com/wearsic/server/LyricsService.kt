package com.wearsic.server

/** Cache entry with an expiry, used by [LyricsService]. */
data class Timed<T>(val value: T, val expiresAt: Long)

private val LYRICS_NON_ALNUM_RE = Regex("[^a-z0-9]+")
private val LYRICS_WHITESPACE_RE = Regex("\\s+")

/**
 * The lyrics facade the API exposes: provider lookup, LRC/plain shaping,
 * and a bounded in-memory cache.
 *
 * Caching is keyed by artist|title|duration-bucket (15 s), which is how
 * the same song on a different album/version is told apart without storing
 * per-video entries for every remix. A miss (unavailable) is cached
 * shorter than a hit so a song whose lyrics appear later can resolve.
 */
class LyricsService(
    private val provider: LyricsProvider,
    private val cache: BoundedCache<String, Timed<LyricsResponse>> = BoundedCache(128),
) {
    private val HIT_TTL_MS = 24L * 60 * 60 * 1000
    private val MISS_TTL_MS = 60L * 60 * 1000

    /** Cache-admin handle (see ServerCaches.kt). */
    internal fun cacheHandles(): Map<String, CacheHandle> =
        mapOf("lyrics" to cache.handle())

    suspend fun lyrics(query: LyricsQuery): LyricsResponse {
        val key = "%s|%s|%d".format(
            normalize(query.artist),
            normalize(query.title),
            query.durationMs.coerceAtLeast(0L) / 15_000L,
        )
        val now = System.currentTimeMillis()
        cache.get(key)?.let { if (it.expiresAt > now) return it.value }

        val response = runCatching { provider.fetch(query) }
            .getOrDefault(LyricsFetchResult.NotAvailable)
            .let { shape(query, it) }

        cache.put(
            key,
            Timed(
                response,
                now + if (response.mode == "unavailable") MISS_TTL_MS else HIT_TTL_MS,
            ),
        )
        return response
    }

    private fun shape(query: LyricsQuery, result: LyricsFetchResult): LyricsResponse =
        when (result) {
            is LyricsFetchResult.Synced -> {
                val parsed = LrcParser.parse(result.lrc)
                when {
                    !parsed.complete -> LyricsResponse.UNAVAILABLE
                    // Implausible timings (provider auto-sync gone wrong):
                    // showing the words untimed beats highlighting lines
                    // tens of seconds away from the audio.
                    !LrcParser.isPlausible(parsed.lines, query.durationMs) -> LyricsResponse(
                        mode = "plain",
                        source = result.source,
                        lines = parsed.lines.map { it.copy(timeMs = null) },
                        plainText = parsed.lines.joinToString("\n") { it.text },
                    )
                    else -> LyricsResponse(
                        mode = "synced",
                        source = result.source,
                        lines = parsed.lines,
                    )
                }
            }

            is LyricsFetchResult.Plain -> {
                val paragraphs = result.text
                    .lines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                LyricsResponse(
                    mode = "plain",
                    source = result.source,
                    lines = paragraphs.map { LyricsLineDto(timeMs = null, text = it) },
                    plainText = result.text.trim().takeIf { it.isNotEmpty() },
                )
            }

            LyricsFetchResult.NotAvailable -> LyricsResponse.UNAVAILABLE
        }

    private fun normalize(s: String): String =
        s.lowercase().replace(LYRICS_NON_ALNUM_RE, " ").trim().replace(LYRICS_WHITESPACE_RE, " ")
}
