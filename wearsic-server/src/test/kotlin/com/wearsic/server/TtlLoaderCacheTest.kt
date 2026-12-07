package com.wearsic.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * Guards the stale-while-revalidate mode used by the artist / account
 * playlist caches: a stale entry answers IMMEDIATELY and refreshes in the
 * background exactly once per burst, and a failed refresh never loses the
 * last good value.
 */
class TtlLoaderCacheTest {

    @Test
    fun `fresh entry is served without the loader`() = runBlocking {
        val cache = TtlLoaderCache<String, Int>(8)
        var loads = 0
        assertEquals(1, cache.getOrLoad("k", ttlMs = 60_000) { loads++; 1 })
        assertEquals(1, cache.getOrLoadStale("k", ttlMs = 60_000, scope = this) { loads++; 2 })
        assertEquals(1, loads)
    }

    @Test
    fun `stale entry answers immediately and refreshes in the background`() = runBlocking {
        val cache = TtlLoaderCache<String, Int>(8)
        var loads = 0
        assertEquals(1, cache.getOrLoad("k", ttlMs = 1) { loads++; 1 })
        delay(5) // expire
        val refreshed = CompletableDeferred<Unit>()
        val served = cache.getOrLoadStale("k", ttlMs = 60_000, scope = this) {
            loads++
            refreshed.complete(Unit)
            2
        }
        // The caller got the STALE value without waiting for the loader…
        assertEquals(1, served)
        // …and the refresh completed afterwards.
        refreshed.await()
        assertEquals(2, loads)
        assertEquals(2, cache.getOrLoadStale("k", ttlMs = 60_000, scope = this) { error("must be fresh") })
    }

    @Test
    fun `a burst of stale reads triggers one refresh`() = runBlocking {
        val cache = TtlLoaderCache<String, Int>(8)
        cache.getOrLoad("k", ttlMs = 1) { 1 }
        delay(5)
        val gate = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        var loads = 0
        val first = cache.getOrLoadStale("k", ttlMs = 60_000, scope = this) {
            loads++
            gate.await()
            done.complete(Unit)
            2
        }
        val second = cache.getOrLoadStale("k", ttlMs = 60_000, scope = this) {
            loads++
            3
        }
        assertEquals(1, first)
        assertEquals(1, second)
        gate.complete(Unit)
        done.await()
        assertEquals(1, loads, "one background refresh for the whole burst")
    }

    @Test
    fun `failed refresh keeps the stale value and retries next read`() = runBlocking {
        val cache = TtlLoaderCache<String, Int>(8)
        cache.getOrLoad("k", ttlMs = 1) { 1 }
        delay(5)
        var attempts = 0
        val failed = CompletableDeferred<Unit>()
        assertEquals(
            1,
            cache.getOrLoadStale("k", ttlMs = 60_000, scope = this) {
                attempts++
                failed.complete(Unit)
                throw IllegalStateException("upstream down")
            },
        )
        failed.await()
        delay(10) // let the finally block clear the refresh marker
        val retried = CompletableDeferred<Unit>()
        assertEquals(
            1,
            cache.getOrLoadStale("k", ttlMs = 60_000, scope = this) {
                attempts++
                retried.complete(Unit)
                7
            },
        )
        retried.await()
        assertEquals(2, attempts, "the failure must not stop the next refresh")
    }

    @Test
    fun `missing entry still loads in the foreground`() = runBlocking {
        val cache = TtlLoaderCache<String, Int>(8)
        assertEquals(9, cache.getOrLoadStale("k", ttlMs = 60_000, scope = this) { 9 })
    }
}
