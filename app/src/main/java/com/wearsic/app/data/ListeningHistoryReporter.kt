package com.wearsic.app.data

import com.wearsic.app.model.PlaybackUiState
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One event persisted for later delivery, with its retry bookkeeping. */
@Serializable
data class QueuedHistoryEvent(
    val id: Long,
    val kind: String,
    val videoId: String,
    val lengthSec: Int = 0,
    val positionSec: Double = 0.0,
    val state: String = "",
    val reason: String = "",
    val createdAtMs: Long = 0,
    val attempts: Int = 0,
    val nextAttemptAtMs: Long = 0,
)

/**
 * Bounded, durable FIFO for history events: a watch that loses the server
 * keeps them in order and flushes later instead of dropping them. Atomic
 * rewrite (temp + rename), same pattern as the server queue.
 */
class HistoryEventQueue(
    private val file: File,
    private val cap: Int = 100,
    private val ttlMs: Long = 24 * 60 * 60 * 1000L,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val items = ArrayList<QueuedHistoryEvent>()
    private var nextId = 1L

    init {
        runCatching {
            if (file.isFile) {
                file.forEachLine { line ->
                    if (line.isNotBlank()) {
                        items.add(json.decodeFromString(QueuedHistoryEvent.serializer(), line))
                    }
                }
            }
        }
        nextId = (items.maxOfOrNull { it.id } ?: 0L) + 1
    }

    @Synchronized
    fun enqueue(events: List<HistoryEvent>, nowMs: Long) {
        pruneLocked(nowMs)
        for (event in events) {
            while (items.size >= cap) items.removeAt(0)
            items.add(
                when (event) {
                    is HistoryEvent.Start -> QueuedHistoryEvent(
                        id = nextId++, kind = "start", videoId = event.videoId,
                        lengthSec = event.lengthSec, createdAtMs = nowMs,
                    )
                    is HistoryEvent.Progress -> QueuedHistoryEvent(
                        id = nextId++, kind = "progress", videoId = event.videoId,
                        positionSec = event.positionSec, state = event.state, createdAtMs = nowMs,
                    )
                    is HistoryEvent.End -> QueuedHistoryEvent(
                        id = nextId++, kind = "end", videoId = event.videoId,
                        positionSec = event.positionSec, reason = event.reason, createdAtMs = nowMs,
                    )
                }
            )
        }
        persist()
    }

    @Synchronized
    fun peek(nowMs: Long): QueuedHistoryEvent? {
        pruneLocked(nowMs)
        return items.firstOrNull()?.takeIf { it.nextAttemptAtMs <= nowMs }
    }

    @Synchronized
    fun remove(id: Long) {
        if (items.removeAll { it.id == id }) persist()
    }

    @Synchronized
    fun retry(id: Long, atMs: Long) {
        val idx = items.indexOfFirst { it.id == id }
        if (idx < 0) return
        items[idx] = items[idx].copy(attempts = items[idx].attempts + 1, nextAttemptAtMs = atMs)
        persist()
    }

    @Synchronized
    fun size(): Int = items.size

    private fun pruneLocked(nowMs: Long) {
        val before = items.size
        items.removeAll { nowMs - it.createdAtMs > ttlMs }
        if (items.size != before) persist()
    }

    private fun persist() {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(items.joinToString("") { json.encodeToString(QueuedHistoryEvent.serializer(), it) + "\n" })
            java.nio.file.Files.move(
                tmp.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }
}

/**
 * Sends the tracker's real events to the server, in order, off the playback
 * path. Gated by the user's "Listening sync" preference; the server's
 * WEARSIC_SEND_HISTORY env is the second gate (it answers accepted=false and
 * the event is dropped instead of retried).
 */
class ListeningHistoryReporter(
    private val repository: WearsicMusicRepository,
    queueFile: File,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val tracker = HistoryEventTracker()
    private val queue = HistoryEventQueue(queueFile)
    private val mutex = Mutex()

    /** Feed every player state; [shareEnabled] is the user's toggle. */
    fun onState(state: PlaybackUiState, shareEnabled: Boolean) {
        if (!shareEnabled) return
        val events = tracker.onState(state, nowMs())
        if (events.isEmpty()) return
        queue.enqueue(events, nowMs())
        // Disk write + delivery must never run on the caller (the playback
        // controller's main-thread scope): the queue rewrites a file per batch.
        scope.launch(Dispatchers.IO) { flush() }
    }

    /** Drains due events, one at a time; stops at the first failure. */
    suspend fun flush() {
        mutex.withLock {
            var budget = 20
            while (budget-- > 0) {
                val head = queue.peek(nowMs()) ?: return
                val ok = when (head.kind) {
                    "start" -> repository.historyStart(head.videoId, head.lengthSec)
                    "progress" -> repository.historyProgress(head.videoId, head.positionSec, head.state)
                    "end" -> repository.historyEnd(head.videoId, head.positionSec, head.reason)
                    else -> Result.success(false)
                }
                if (ok.isSuccess) {
                    // accepted=false (server feature off) is also final.
                    queue.remove(head.id)
                } else {
                    val backoff = minOf(10 * 60_000L, 2_000L * (1L shl head.attempts.coerceAtMost(8)))
                    queue.retry(head.id, nowMs() + backoff)
                    return
                }
            }
        }
    }

    /** Visible for tests/diagnostics. */
    fun pending(): Int = queue.size()
}
