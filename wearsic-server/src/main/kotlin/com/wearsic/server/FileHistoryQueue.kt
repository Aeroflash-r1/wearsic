package com.wearsic.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

// Extracted verbatim from HistoryTracking.kt.
@Serializable
data class QueuedHistoryRequest(
    val id: Long,
    val request: HistoryRequest,
    val attempts: Int = 0,
    val nextAttemptAtMs: Long = 0,
    val lastError: String? = null,
)

/**
 * Small durable FIFO for tracking requests, one JSON document rewritten
 * atomically on every mutation (the queue is tiny and events are rare).
 * Strict FIFO: the head is retried before anything behind it, so a session's
 * start ping can never be overtaken by its watch-time ping.
 *
 * The signed URLs live here only as long as needed (TTL), exactly like the
 * cookie in SQLite; they are never logged.
 */
class FileHistoryQueue(
    private val file: File,
    private val cap: Int = 200,
    private val ttlMs: Long = 24 * 60 * 60 * 1000L,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val items = ArrayList<QueuedHistoryRequest>()
    private var nextId = 1L

    init {
        load()
    }

    @Synchronized
    fun enqueue(request: HistoryRequest, nowMs: Long): QueuedHistoryRequest {
        pruneLocked(nowMs)
        while (items.size >= cap) items.removeAt(0)
        val item = QueuedHistoryRequest(id = nextId++, request = request)
        items.add(item)
        persist()
        return item
    }

    /** First item in FIFO order that is due; null when the head is backing off. */
    @Synchronized
    fun nextDue(nowMs: Long): QueuedHistoryRequest? {
        pruneLocked(nowMs)
        val head = items.firstOrNull() ?: return null
        return head.takeIf { it.nextAttemptAtMs <= nowMs }
    }

    @Synchronized
    fun remove(id: Long) {
        if (items.removeAll { it.id == id }) persist()
    }

    @Synchronized
    fun retry(id: Long, atMs: Long, error: String) {
        val idx = items.indexOfFirst { it.id == id }
        if (idx < 0) return
        items[idx] = items[idx].copy(attempts = items[idx].attempts + 1, nextAttemptAtMs = atMs, lastError = error)
        persist()
    }

    @Synchronized
    fun attemptsOf(id: Long): Int = items.firstOrNull { it.id == id }?.attempts ?: 0

    @Synchronized
    fun count(): Int = items.size

    @Synchronized
    fun prune(nowMs: Long): Int = pruneLocked(nowMs)

    private fun pruneLocked(nowMs: Long): Int {
        val before = items.size
        items.removeAll { nowMs - it.request.createdAtMs > ttlMs }
        val removed = before - items.size
        if (removed > 0) persist()
        return removed
    }

    private fun load() {
        if (!file.isFile) return
        runCatching {
            file.forEachLine { line ->
                if (line.isNotBlank()) {
                    items.add(json.decodeFromString(QueuedHistoryRequest.serializer(), line))
                }
            }
        }.onFailure {
            // A corrupt queue must never break playback; start clean.
            historyLog.warn("history queue unreadable, starting empty: {}", it.message)
            items.clear()
        }
        nextId = (items.maxOfOrNull { it.id } ?: 0L) + 1
    }

    private fun persist() {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(items.joinToString("") { json.encodeToString(QueuedHistoryRequest.serializer(), it) + "\n" })
            java.nio.file.Files.move(
                tmp.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
            // The queue holds signed tracking URLs: keep it owner-only
            // instead of relying on the process umask. Best-effort — a
            // filesystem without POSIX permissions simply keeps defaults.
            runCatching {
                java.nio.file.Files.setPosixFilePermissions(
                    file.toPath(),
                    setOf(
                        java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                        java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                    ),
                )
            }
        }.onFailure {
            historyLog.warn("history queue persist failed: {}", it.message)
        }
    }
}
