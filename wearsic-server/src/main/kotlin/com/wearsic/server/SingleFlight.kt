package com.wearsic.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared computation with reference-counted interest.
 *
 * A cancelled caller no longer cancels work that another caller still needs.
 * When the last interested caller leaves, the shared computation is cancelled.
 * This is important for stream extraction because foreground playback may join
 * a background prefetch for the same video.
 */
class SingleFlight<K : Any, V> {

    private data class Entry<V>(
        val deferred: Deferred<V>,
        val interests: AtomicInteger,
    )

    private val inFlight = ConcurrentHashMap<K, Entry<V>>()

    suspend fun run(key: K, block: suspend () -> V): V {
        val callerContext = currentCoroutineContext()
        // Join-or-create is ONE atomic map operation. The previous
        // read-then-increment shape had a race with the last waiter's
        // cleanup: a newcomer could increment an entry whose final
        // decrement had just reached zero, and then have the shared work
        // cancelled underneath it. compute() serializes both sides per key.
        val entry = inFlight.compute(key) { _, existing ->
            if (existing != null && !existing.deferred.isCompleted) {
                existing.interests.incrementAndGet()
                existing
            } else {
                val supervisor = SupervisorJob()
                val deferred = CoroutineScope(
                    supervisor + callerContext.minusKey(Job)
                ).async(start = CoroutineStart.LAZY) {
                    try {
                        block()
                    } finally {
                        supervisor.complete()
                    }
                }
                Entry(deferred, AtomicInteger(1))
            }
        }!!

        entry.deferred.start()

        var cancelAfter: Deferred<V>? = null
        try {
            return entry.deferred.await()
        } finally {
            inFlight.compute(key) { _, current ->
                if (current !== entry) {
                    current
                } else if (entry.interests.decrementAndGet() <= 0) {
                    // Remove first, cancel after compute() returns: cancel()
                    // can synchronously resume waiters, and re-entering the
                    // map from inside compute() would throw.
                    cancelAfter = entry.deferred
                    null
                } else {
                    entry
                }
            }
            cancelAfter?.cancel()
        }
    }

    val size: Int get() = inFlight.size

    fun contains(key: K): Boolean = inFlight[key]?.deferred?.isActive == true

    fun interests(key: K): Int = inFlight[key]?.interests?.get() ?: 0
}
