package com.wearsic.server

/**
 * Uniform handle over every in-memory cache the server owns, so the
 * cache-admin endpoints (`GET /api/cache/status`,
 * `POST /api/cache/clear`) can report sizes and flush entries without
 * knowing each cache's key/value types.
 *
 * Sizes and removal counts only — keys and values never leave the process
 * through this surface. Disk caches (transcoded audio files) are
 * deliberately NOT covered: deleting files under in-flight streams is a
 * different operation from dropping a memory entry.
 */
internal class CacheHandle(
    val maxSize: Int,
    private val sizeFn: () -> Int,
    private val clearFn: () -> Int,
) {
    val size: Int get() = sizeFn()

    /** Drops all entries; returns how many were removed. */
    fun clear(): Int = clearFn()
}

internal fun <K, V> BoundedCache<K, V>.handle(): CacheHandle =
    CacheHandle(maxSize, { size }, { val n = size; clear(); n })

internal fun <K : Any, V : Any> TtlLoaderCache<K, V>.handle(): CacheHandle =
    CacheHandle(maxSize, { size }, { val n = size; clear(); n })

internal fun RecommendationCache.handle(): CacheHandle =
    CacheHandle(maxEntries, { size }, { clear() })
