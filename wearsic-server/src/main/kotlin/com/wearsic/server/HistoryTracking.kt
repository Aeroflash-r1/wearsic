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
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

private val historyLog = LoggerFactory.getLogger("history")

// ---------------------------------------------------------------------------
// Wire models (watch <-> server)
// ---------------------------------------------------------------------------

@Serializable
data class HistoryStartRequest(val videoId: String, val lengthSec: Int = 0)

@Serializable
data class HistoryProgressRequest(
    val videoId: String,
    val positionSec: Double,
    /** playing | paused | buffering. Only "playing" advances played time. */
    val state: String = "playing",
)

@Serializable
data class HistoryEndRequest(
    val videoId: String,
    val positionSec: Double = 0.0,
    /** completed | skipped | stopped */
    val reason: String = "stopped",
)

@Serializable
data class HistoryEventAck(
    val accepted: Boolean,
    val reason: String? = null,
    val queued: Int = 0,
)

@Serializable
data class HistoryStatus(
    val enabled: Boolean,
    val mode: String,
    val authExpired: Boolean,
    val activeSessions: Int,
    val queued: Int,
    val sent: Long,
    val failed: Long,
    val dropped: Long,
)

// ---------------------------------------------------------------------------
// Config
// ---------------------------------------------------------------------------

enum class HistoryMode { OFF, DRY, LIVE }

data class HistoryConfig(
    val mode: HistoryMode = HistoryMode.OFF,
    /** Watch-time ping interval, in seconds of real playback. */
    val pingIntervalSec: Double = 20.0,
    /** Finalize a session that has not heard from the watch for this long. */
    val sessionTimeoutSec: Long = 120,
    val queueCap: Int = 200,
    val queueTtlMs: Long = 24 * 60 * 60 * 1000L,
    val maxAttempts: Int = 6,
    val requestTimeoutMs: Long = 5_000,
) {
    val enabled: Boolean get() = mode != HistoryMode.OFF
    val dryRun: Boolean get() = mode == HistoryMode.DRY

    companion object {
        /** WEARSIC_SEND_HISTORY: unset/0 = off, "dry" = dry-run, 1/true/live = live. */
        fun fromEnv(value: String?): HistoryConfig {
            val mode = when (value?.trim()?.lowercase()) {
                "1", "true", "yes", "on", "live" -> HistoryMode.LIVE
                "dry" -> HistoryMode.DRY
                else -> HistoryMode.OFF
            }
            return HistoryConfig(mode = mode)
        }
    }
}

// ---------------------------------------------------------------------------
// Reference data: tracking URLs for one play
// ---------------------------------------------------------------------------

/**
 * The three URLs from the authenticated player response's `playbackTracking`.
 * They are signed and must never be logged. The client adds
 * `ver=2&c=WEB_REMIX&cpn=...` itself (verified against SimpMusic and
 * ytmusicapi); the URLs do not carry a cpn.
 */
data class PlaybackTrackingInfo(
    val playbackUrl: String,
    val watchtimeUrl: String,
    val atrUrl: String? = null,
    val lengthSec: Int = 0,
)

// ---------------------------------------------------------------------------
// cpn (client playback nonce)
// ---------------------------------------------------------------------------

internal object Cpn {
    const val ALPHABET: String = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"
    const val LENGTH: Int = 16
    private val random = SecureRandom()

    /** 16 URL-safe random characters, constant for one play. */
    fun generate(): String = buildString(LENGTH) {
        repeat(LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
    }
}

// ---------------------------------------------------------------------------
// Played ranges
// ---------------------------------------------------------------------------

/**
 * Real played media ranges for one session, in seconds.
 *
 * Segments are added only when the watch's position advanced continuously
 * (see [HistoryTrackingService]); a seek never adds the jumped-over gap.
 * Each segment is reported at most once, in order, so a re-listen after a
 * seek back is reported as its own segment instead of being discarded as
 * "already before the cursor".
 */
class PlayedRanges(private val maxSegments: Int = 500) {
    private data class Span(val from: Double, val to: Double)
    private val spans = ArrayList<Span>()
    private var reported = 0

    fun add(from: Double, to: Double) {
        if (to <= from) return
        val last = spans.lastOrNull()
        if (last != null && spans.size > reported && from <= last.to + 0.75) {
            spans[spans.size - 1] = Span(last.from, max(last.to, to))
        } else {
            spans.add(Span(from, to))
        }
        // Bound memory on a pathological session: forget the oldest spans
        // (reported ones first, they can never be needed again).
        while (spans.size > maxSegments) {
            spans.removeAt(0)
            if (reported > 0) reported--
        }
    }

    fun hasUnreported(): Boolean = reported < spans.size

    /** Unreported segments as the st/et pair lists the API expects. Marks them reported. */
    fun drainPairs(): Pair<List<Double>, List<Double>>? {
        if (!hasUnreported()) return null
        val fresh = spans.subList(reported, spans.size)
        val st = fresh.map { round2(it.from) }
        val et = fresh.map { round2(it.to) }
        reported = spans.size
        return st to et
    }

    /** Seconds of distinct media actually played so far. */
    fun playedSeconds(): Double {
        if (spans.isEmpty()) return 0.0
        val sorted = spans.sortedBy { it.from }
        var total = 0.0
        var curFrom = sorted[0].from
        var curTo = sorted[0].to
        for (s in sorted.drop(1)) {
            if (s.from <= curTo) {
                curTo = max(curTo, s.to)
            } else {
                total += curTo - curFrom
                curFrom = s.from
                curTo = s.to
            }
        }
        return total + (curTo - curFrom)
    }

    private fun round2(v: Double): Double = kotlin.math.round(v * 100.0) / 100.0
}

// ---------------------------------------------------------------------------
// Persistent queue
// ---------------------------------------------------------------------------

@Serializable
data class HistoryParam(val name: String, val value: String)

@Serializable
data class HistoryRequest(
    /** start | watchtime | atr */
    val kind: String,
    val method: String,
    /** Base tracking URL. Signed: never logged, never committed. */
    val url: String,
    val params: List<HistoryParam> = emptyList(),
    val videoId: String,
    val cpn: String,
    val createdAtMs: Long,
)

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
        }.onFailure {
            historyLog.warn("history queue persist failed: {}", it.message)
        }
    }
}

// ---------------------------------------------------------------------------
// HTTP result
// ---------------------------------------------------------------------------

data class HistorySendResult(
    val status: Int,
    /** 401/403 or a redirect to a Google login: stop sending until the cookie changes. */
    val authExpired: Boolean = false,
    val retryable: Boolean = false,
)

// ---------------------------------------------------------------------------
// Service
// ---------------------------------------------------------------------------

/**
 * Registers real plays with YouTube Music and reports watch time.
 *
 * Evidence for the protocol (see STUDY.md): SimpMusic's core scraper posts the
 * player response's `playbackTracking` URLs with `ver=2&c=WEB_REMIX&cpn=...`
 * (start), `st`/`et` (watch time) and the ATR ping; ytmusicapi's
 * `add_history_item` does the start ping alone and treats 204 as success.
 * The URLs are obtained from the SAME authenticated VISIONOS player call
 * Wearsic already uses, so no PO token or WEB_REMIX player is needed.
 *
 * Everything here runs off the audio path: the endpoints only mutate a small
 * in-memory session and the sends happen on a serialized background worker.
 * Only real positions reported by the watch are ever sent - no synthetic
 * watch time.
 */
class HistoryTrackingService(
    val config: HistoryConfig,
    private val queue: FileHistoryQueue,
    private val scope: CoroutineScope,
    /** Resolve tracking URLs for a video (background player call). Never on the audio path. */
    private val resolveTracking: suspend (String) -> PlaybackTrackingInfo? = { null },
    /** Transport seam: production posts to YouTube, tests record the request. */
    private val send: suspend (HistoryRequest) -> HistorySendResult = { HistorySendResult(0, retryable = true) },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val nowNs: () -> Long = System::nanoTime,
) {
    private class Session(val videoId: String, val cpn: String, startedAtNs: Long) {
        var lengthSec: Int = 0
        val ranges = PlayedRanges()
        var tracking: PlaybackTrackingInfo? = null
        var resolveStarted: Boolean = false
        var resolveFailed: Boolean = false
        var atrQueued: Boolean = false
        var lastPosSec: Double = 0.0
        var lastEventNs: Long = startedAtNs
        var playing: Boolean = true
        var lastPingNs: Long = 0L
        var finalized: Boolean = false
        var finalReason: String? = null
    }

    private val sessions = ConcurrentHashMap<String, Session>()
    private val sent = AtomicLong()
    private val failed = AtomicLong()
    private val dropped = AtomicLong()

    @Volatile private var authExpired: Boolean = false
    @Volatile private var authExpiredCookieHash: String? = null

    val enabled: Boolean get() = config.enabled

    // ------------------------------------------------------------------
    // Event API (fast, non-blocking)
    // ------------------------------------------------------------------

    fun onStart(videoId: String, lengthSec: Int): HistoryEventAck {
        if (!config.enabled) return HistoryEventAck(false, "disabled")
        if (!YoutubeGateway.VIDEO_ID_RE.matches(videoId)) return HistoryEventAck(false, "invalid_video")
        val session = sessions.computeIfAbsent(videoId) { Session(videoId, Cpn.generate(), nowNs()) }
        synchronized(session) {
            if (lengthSec > 0) session.lengthSec = lengthSec
            session.lastEventNs = nowNs()
            session.playing = true
        }
        ensureTracking(session)
        return HistoryEventAck(true, queued = queue.count())
    }

    fun onProgress(videoId: String, positionSec: Double, state: String): HistoryEventAck {
        if (!config.enabled) return HistoryEventAck(false, "disabled")
        if (!YoutubeGateway.VIDEO_ID_RE.matches(videoId)) return HistoryEventAck(false, "invalid_video")
        // Out-of-order / post-restart progress: adopt it as a session rather
        // than dropping real data. A later start only fills in the length.
        val session = sessions.computeIfAbsent(videoId) { Session(videoId, Cpn.generate(), nowNs()) }
        synchronized(session) {
            accountLocked(session, positionSec, state)
            // A pause/seek flushes what was really played; playing pings on cadence.
            maybeQueueWatchtimeLocked(session, force = state != "playing")
        }
        ensureTracking(session)
        return HistoryEventAck(true, queued = queue.count())
    }

    fun onEnd(videoId: String, positionSec: Double, reason: String): HistoryEventAck {
        if (!config.enabled) return HistoryEventAck(false, "disabled")
        val session = sessions.remove(videoId) ?: return HistoryEventAck(true, "no_session")
        synchronized(session) {
            accountLocked(session, positionSec, "paused")
            session.finalized = true
            session.finalReason = reason
            // The resolve callback sends the start ping (and the final watch
            // time) when it lands after this point.
            if (session.tracking != null) queueFinalLocked(session)
        }
        return HistoryEventAck(true, queued = queue.count())
    }

    /** Server-side timeout: the watch vanished, close the session honestly. */
    internal fun sweepSessions() {
        val now = nowNs()
        for ((videoId, session) in sessions) {
            val stale = synchronized(session) {
                (now - session.lastEventNs) / 1_000_000_000L > config.sessionTimeoutSec
            }
            if (stale && sessions.remove(videoId, session)) {
                synchronized(session) {
                    session.finalized = true
                    session.finalReason = "stopped"
                    if (session.tracking != null) queueFinalLocked(session)
                }
                historyLog.info(
                    "history session {} timed out after {}s, last position {:.0f}s",
                    videoId, config.sessionTimeoutSec, session.lastPosSec,
                )
            }
        }
    }

    fun status(): HistoryStatus = HistoryStatus(
        enabled = config.enabled,
        mode = config.mode.name.lowercase(),
        authExpired = authExpired,
        activeSessions = sessions.size,
        queued = queue.count(),
        sent = sent.get(),
        failed = failed.get(),
        dropped = dropped.get(),
    )

    // ------------------------------------------------------------------
    // Session accounting
    // ------------------------------------------------------------------

    /**
     * Folds one real position into the session's played ranges.
     *
     * The gap between two events is only counted as played when the media
     * position advanced by no more than the wall time that passed (with
     * slack for event jitter). A forward seek jumps further than that and a
     * backward seek is negative: neither is ever counted as listening.
     */
    private fun accountLocked(session: Session, positionSec: Double, state: String) {
        val now = nowNs()
        val elapsedSec = (now - session.lastEventNs) / 1_000_000_000.0
        val pos = positionSec.coerceAtLeast(0.0)
        val playingNow = state == "playing"
        val delta = pos - session.lastPosSec
        if (session.playing && delta > 0 && delta <= elapsedSec * 1.5 + 3.0) {
            session.ranges.add(session.lastPosSec, pos)
        }
        session.lastPosSec = pos
        session.lastEventNs = now
        session.playing = playingNow
    }

    private fun maybeQueueWatchtimeLocked(session: Session, force: Boolean) {
        val tracking = session.tracking ?: return
        if (!session.ranges.hasUnreported()) return
        val now = nowNs()
        if (!force && (now - session.lastPingNs) / 1_000_000_000.0 < config.pingIntervalSec) return
        val pairs = session.ranges.drainPairs() ?: return
        session.lastPingNs = now
        enqueueWatchtime(session, tracking, pairs.first, pairs.second)
        if (!session.atrQueued && tracking.atrUrl != null) {
            session.atrQueued = true
            // ATR goes after the first watch-time ping, like the reference.
            enqueue(
                HistoryRequest(
                    kind = "atr", method = "POST", url = tracking.atrUrl,
                    params = listOf(HistoryParam("cpn", session.cpn)),
                    videoId = session.videoId, cpn = session.cpn, createdAtMs = nowMs(),
                )
            )
        }
    }

    private fun queueFinalLocked(session: Session) {
        val tracking = session.tracking ?: return
        val length = session.lengthSec
        val completed = session.finalReason == "completed" ||
            (length > 0 && session.lastPosSec >= length - 2.0)
        if (completed && length > 0) {
            // The reference sends st=len&et=len on a completed play.
            enqueueWatchtime(session, tracking, listOf(length.toDouble()), listOf(length.toDouble()))
        } else {
            maybeQueueWatchtimeLocked(session, force = true)
        }
    }

    private fun ensureTracking(session: Session) {
        synchronized(session) {
            if (session.tracking != null || session.resolveStarted) return
            session.resolveStarted = true
        }
        scope.launch {
            val info = try {
                resolveTracking(session.videoId)
            } catch (e: Exception) {
                historyLog.info("history resolve failed for {}: {}", session.videoId, e::class.simpleName)
                null
            }
            synchronized(session) {
                if (info == null) {
                    session.resolveFailed = true
                    return@synchronized
                }
                session.tracking = info
                if (session.lengthSec <= 0 && info.lengthSec > 0) session.lengthSec = info.lengthSec
                enqueue(
                    HistoryRequest(
                        kind = "start", method = "GET", url = info.playbackUrl,
                        params = listOf(
                            HistoryParam("ver", "2"),
                            HistoryParam("c", "WEB_REMIX"),
                            HistoryParam("cpn", session.cpn),
                        ),
                        videoId = session.videoId, cpn = session.cpn, createdAtMs = nowMs(),
                    )
                )
                if (session.finalized) queueFinalLocked(session) else maybeQueueWatchtimeLocked(session, force = true)
            }
        }
    }

    private fun enqueueWatchtime(
        session: Session,
        tracking: PlaybackTrackingInfo,
        st: List<Double>,
        et: List<Double>,
    ) {
        if (st.isEmpty() || st.size != et.size) return
        enqueue(
            HistoryRequest(
                kind = "watchtime", method = "GET", url = tracking.watchtimeUrl,
                params = listOf(
                    HistoryParam("ver", "2"),
                    HistoryParam("c", "WEB_REMIX"),
                    HistoryParam("cpn", session.cpn),
                    HistoryParam("st", st.joinToString(",") { fmt(it) }),
                    HistoryParam("et", et.joinToString(",") { fmt(it) }),
                ),
                videoId = session.videoId, cpn = session.cpn, createdAtMs = nowMs(),
            )
        )
    }

    private fun enqueue(request: HistoryRequest) {
        queue.enqueue(request, nowMs())
        historyLog.debug("history queued {} for {} (queue={})", request.kind, request.videoId, queue.count())
    }

    // ------------------------------------------------------------------
    // Background worker
    // ------------------------------------------------------------------

    fun start() {
        if (!config.enabled) {
            historyLog.info("history sharing disabled (WEARSIC_SEND_HISTORY not set)")
            return
        }
        historyLog.info("history sharing enabled in {} mode", config.mode.name.lowercase())
        scope.launch {
            while (scope.isActive) {
                val worked = processQueueOnce()
                delay(if (worked) 750 else 500)
            }
        }
        scope.launch {
            while (scope.isActive) {
                delay(5_000)
                sweepSessions()
            }
        }
    }

    /** One queue step. Exposed for deterministic tests. */
    internal suspend fun processQueueOnce(): Boolean {
        queue.prune(nowMs())
        val item = queue.nextDue(nowMs()) ?: return false
        if (authExpired) {
            if (cookieMayHaveChanged()) {
                authExpired = false
                authExpiredCookieHash = null
                historyLog.info("history auth retry: cookie changed")
            } else {
                return false
            }
        }
        val req = item.request
        if (config.dryRun) {
            logRedacted(req, status = "dry-run", ms = 0, queueLen = queue.count())
            queue.remove(item.id)
            return true
        }
        val started = nowNs()
        val result = try {
            send(req)
        } catch (e: Exception) {
            HistorySendResult(0, retryable = true)
        }
        val ms = (nowNs() - started) / 1_000_000
        when {
            result.status in 200..299 -> {
                queue.remove(item.id)
                sent.incrementAndGet()
                logRedacted(req, status = result.status.toString(), ms = ms, queueLen = queue.count())
            }
            result.authExpired -> {
                authExpired = true
                authExpiredCookieHash = currentCookieHash()
                failed.incrementAndGet()
                queue.retry(item.id, nowMs() + 60_000, "auth expired")
                historyLog.warn(
                    "history auth expired (HTTP {}); pausing sends until the cookie changes. queue={}",
                    result.status, queue.count(),
                )
            }
            result.retryable && item.attempts + 1 < config.maxAttempts -> {
                failed.incrementAndGet()
                val backoff = min(15 * 60_000L, 2_000L * (1L shl (item.attempts + 1)))
                queue.retry(item.id, nowMs() + backoff, "http ${result.status}")
                historyLog.info(
                    "history retry {} in {}ms (HTTP {}, attempts {}/{}) queue={}",
                    req.kind, backoff, result.status, item.attempts + 1, config.maxAttempts, queue.count(),
                )
            }
            else -> {
                queue.remove(item.id)
                dropped.incrementAndGet()
                historyLog.warn(
                    "history dropped {} after {} attempt(s): HTTP {} queue={}",
                    req.kind, item.attempts + 1, result.status, queue.count(),
                )
            }
        }
        return true
    }

    private fun cookieMayHaveChanged(): Boolean {
        val hash = currentCookieHash() ?: return false
        return hash != authExpiredCookieHash
    }

    private fun currentCookieHash(): String? =
        YoutubeSession.cookie?.let { sha256Short(it) }

    /**
     * Structured, secret-free log line: kind, URL host, path length, parameter
     * NAMES (never values), status, latency and queue length.
     */
    private fun logRedacted(req: HistoryRequest, status: String, ms: Long, queueLen: Int) {
        val host = runCatching { URI(req.url).host }.getOrDefault("?")
        val pathLen = runCatching { URI(req.url).path?.length ?: 0 }.getOrDefault(0)
        historyLog.info(
            "history {} host={} pathLen={} params=[{}] status={} ms={} queue={}",
            req.kind, host, pathLen, req.params.joinToString(",") { it.name }, status, ms, queueLen,
        )
    }

    companion object {
        internal fun sha256Short(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
                .take(8).joinToString("") { "%02x".format(it) }

        private fun fmt(v: Double): String =
            if (v == v.toLong().toDouble()) v.toLong().toString() else "%.2f".format(java.util.Locale.ROOT, v)
    }
}

// ---------------------------------------------------------------------------
// Production HTTP transport
// ---------------------------------------------------------------------------

/**
 * Posts one tracking request to YouTube with the stored cookie and a fresh
 * SAPISIDHASH. The tracking URLs point at s.youtube.com; the reference
 * rewrites them to music.youtube.com before calling, and the hash origin is
 * music.youtube.com, so the same rewrite is applied here.
 *
 * Time-boxed to [HistoryConfig.requestTimeoutMs]; never throws to the caller.
 */
internal suspend fun sendHistoryRequest(
    request: HistoryRequest,
    config: HistoryConfig,
    cookie: String? = YoutubeSession.cookie,
    http: java.net.http.HttpClient = InnerTubeHttp.client,
): HistorySendResult {
    if (cookie.isNullOrBlank()) return HistorySendResult(401, authExpired = true)
    val base = request.url.replace("https://s.youtube.com", "https://music.youtube.com")
    val url = appendParams(base, request.params)
    val builder = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofMillis(config.requestTimeoutMs))
        .header("Accept", "*/*")
        .header("Origin", "https://music.youtube.com")
        .header("X-Goog-AuthUser", YoutubeSession.authUser.toString())
        .header("X-YouTube-Client-Name", "67")
        .header("X-YouTube-Client-Version", YTMusicService.clientVersion())
        .header("Cookie", cookie)
    YouTubeAccountService.sapisidHash(cookie, "https://music.youtube.com", System.currentTimeMillis())
        ?.let { builder.header("Authorization", it) }
    if (request.method == "POST") {
        builder.POST(HttpRequest.BodyPublishers.noBody())
    } else {
        builder.GET()
    }
    val response = try {
        http.sendAsync(builder.build(), HttpResponse.BodyHandlers.discarding()).await()
    } catch (e: Exception) {
        return HistorySendResult(0, retryable = true)
    }
    val location = response.headers().firstValue("location").orElse("")
    val authExpired = response.statusCode() == 401 || response.statusCode() == 403 ||
        (response.statusCode() in 300..399 && (location.contains("accounts.google.com") || location.contains("ServiceLogin")))
    return HistorySendResult(
        status = response.statusCode(),
        authExpired = authExpired,
        retryable = response.statusCode() == 429 || response.statusCode() >= 500 || response.statusCode() == 0,
    )
}

/** Appends params without duplicating names already present in the URL. */
internal fun appendParams(url: String, params: List<HistoryParam>): String {
    if (params.isEmpty()) return url
    val existing = runCatching { URI(url).rawQuery.orEmpty() }
        .getOrDefault("")
        .split('&')
        .mapNotNull { it.substringBefore('=').takeIf { n -> n.isNotEmpty() } }
        .toSet()
    val extra = params.filter { it.name !in existing }
        .joinToString("&") { "${it.name}=${java.net.URLEncoder.encode(it.value, Charsets.UTF_8)}" }
    if (extra.isEmpty()) return url
    return url + (if (url.contains('?')) "&" else "?") + extra
}
