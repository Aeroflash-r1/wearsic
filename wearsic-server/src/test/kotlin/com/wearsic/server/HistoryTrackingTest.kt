package com.wearsic.server

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.http.HttpClient
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Listening-history reporting: cpn, real played ranges, final pings, the
 * durable queue, out-of-order/duplicate events, auth expiry, dry-run and the
 * exact wire request (against a local recording endpoint).
 */
class HistoryTrackingTest {

    private val vid = "dQw4w9WgXcQ"

    private fun tracking(length: Int = 100) = PlaybackTrackingInfo(
        playbackUrl = "https://s.youtube.com/api/stats/playback?docid=$vid&len=$length",
        watchtimeUrl = "https://s.youtube.com/api/stats/watchtime?docid=$vid&len=$length",
        atrUrl = "https://s.youtube.com/api/stats/atr?docid=$vid&len=$length",
        lengthSec = length,
        visitorData = "Cg-visitor-test",
    )

    private inner class Harness(
        mode: HistoryMode = HistoryMode.LIVE,
        config: HistoryConfig = HistoryConfig(mode = mode, pingIntervalSec = 20.0, sessionTimeoutSec = 120),
    ) {
        val dir: File = Files.createTempDirectory("wearsic-history-test").toFile()
        var nowMs = 1_000_000L
        var nowNs = 1_000_000_000L
        val queue = FileHistoryQueue(File(dir, "queue.jsonl"), cap = 50, ttlMs = 3_600_000)
        val sent = ArrayList<HistoryRequest>()
        var sendResult: suspend (HistoryRequest) -> HistorySendResult = { HistorySendResult(204) }
        var resolved: PlaybackTrackingInfo? = tracking()
        var resolveCalls: Int = 0
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val service = HistoryTrackingService(
            config = config,
            queue = queue,
            scope = scope,
            resolveTracking = { resolveCalls++; resolved },
            send = { req -> sent += req; sendResult(req) },
            nowMs = { nowMs },
            nowNs = { nowNs },
        )

        fun tick(seconds: Long) {
            nowMs += seconds * 1000
            nowNs += seconds * 1_000_000_000
        }

        suspend fun drain() {
            while (service.processQueueOnce()) Unit
        }

        fun requests(kind: String) = sent.filter { it.kind == kind }
    }

    private fun HistoryRequest.param(name: String): String? =
        params.firstOrNull { it.name == name }?.value

    /** Watch-time pings that carry real media, without the closing marker. */
    private fun Harness.watchtimeSegments() =
        requests("watchtime").filter { it.param("st") != it.param("et") }

    // ------------------------------------------------------------------
    // cpn
    // ------------------------------------------------------------------

    @Test
    fun `cpn is 16 url-safe characters and random per play`() {
        val a = Cpn.generate()
        val b = Cpn.generate()
        assertEquals(16, a.length)
        assertTrue(a.all { it in Cpn.ALPHABET }, "unexpected cpn character in $a")
        assertNotEquals(a, b)
    }

    // ------------------------------------------------------------------
    // Played ranges
    // ------------------------------------------------------------------

    @Test
    fun `normal playback accumulates one continuous range`() = runBlocking {
        val h = Harness()
        h.service.onStart(vid, 100)
        h.tick(15); h.service.onProgress(vid, 15.0, "playing")
        h.tick(15); h.service.onProgress(vid, 30.0, "playing")
        h.drain()
        val wt = h.requests("watchtime").single()
        assertEquals("0", wt.param("st"))
        assertEquals("30", wt.param("et"))
    }

    @Test
    fun `seek forward is never counted as listening`() = runBlocking {
        val h = Harness()
        h.service.onStart(vid, 100)
        h.tick(10); h.service.onProgress(vid, 10.0, "playing")
        h.tick(1); h.service.onProgress(vid, 70.0, "playing") // jump: rejected
        h.tick(10); h.service.onProgress(vid, 80.0, "playing")
        h.service.onEnd(vid, 80.0, "skipped")
        h.drain()
        val wt = h.watchtimeSegments().last()
        assertEquals("0,70", wt.param("st"))
        assertEquals("10,80", wt.param("et"))
    }

    @Test
    fun `seek back over a reported range adds no watch time`() = runBlocking {
        val h = Harness()
        h.service.onStart(vid, 100)
        h.tick(30); h.service.onProgress(vid, 30.0, "playing") // ping 0-30
        h.tick(1); h.service.onProgress(vid, 10.0, "playing")  // seek back
        h.tick(15); h.service.onProgress(vid, 25.0, "playing") // re-listen 10-25
        h.service.onEnd(vid, 25.0, "skipped")
        h.drain()
        // 10-25 is already inside the reported 0-30: reporting it again would
        // inflate watch time.
        val wt = h.watchtimeSegments()
        assertEquals(1, wt.size)
        assertEquals("0", wt[0].param("st")); assertEquals("30", wt[0].param("et"))
    }

    @Test
    fun `cadence counts real played seconds, not server wall time`() = runBlocking {
        val h = Harness()
        h.service.onStart(vid, 100)
        h.tick(19); h.service.onProgress(vid, 19.0, "playing")
        h.drain()
        assertTrue(h.requests("watchtime").isEmpty(), "19s of media must not ping yet")
        h.tick(2); h.service.onProgress(vid, 21.0, "playing")
        h.drain()
        val wt = h.requests("watchtime").single()
        assertEquals("0", wt.param("st")); assertEquals("21", wt.param("et"))
    }

    @Test
    fun `buffering stall adds no played seconds`() = runBlocking {
        val h = Harness()
        h.service.onStart(vid, 100)
        h.tick(10); h.service.onProgress(vid, 10.0, "playing")
        h.tick(60); h.service.onProgress(vid, 10.0, "buffering") // 60s wall, 0s media
        h.tick(1); h.service.onProgress(vid, 11.0, "playing")
        h.drain()
        // The 10s already played are flushed when buffering starts, but the
        // 60s stall itself never becomes watch time.
        val wt = h.requests("watchtime")
        assertEquals(1, wt.size)
        assertEquals("0", wt[0].param("st"))
        assertEquals("10", wt[0].param("et"))
    }

    @Test
    fun `start only mode registers the play and sends no watch time`() = runBlocking {
        val h = Harness(config = HistoryConfig(mode = HistoryMode.START_ONLY))
        h.service.onStart(vid, 100)
        h.tick(30); h.service.onProgress(vid, 30.0, "playing")
        h.service.onEnd(vid, 30.0, "skipped")
        h.drain()
        assertEquals(listOf("start"), h.sent.map { it.kind })
    }

    @Test
    fun `feature off never resolves tracking or queues anything`() {
        val h = Harness(config = HistoryConfig(mode = HistoryMode.OFF))
        h.service.onStart(vid, 100)
        h.service.onProgress(vid, 10.0, "playing")
        h.service.onEnd(vid, 10.0, "stopped")
        assertEquals(0, h.resolveCalls)
        assertEquals(0, h.queue.count())
    }

    @Test
    fun `a hanging tracking send never blocks the event API`() = runBlocking {
        val h = Harness()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gate = kotlinx.coroutines.CompletableDeferred<HistorySendResult>()
        h.sendResult = { _: HistoryRequest -> entered.complete(Unit); gate.await() }
        h.service.onStart(vid, 100)
        val worker = launch(Dispatchers.Default) { h.service.processQueueOnce() }
        entered.await() // the send is now hung inside the worker
        val t0 = System.nanoTime()
        h.service.onProgress(vid, 5.0, "playing")
        h.service.onEnd(vid, 5.0, "skipped")
        val status = h.service.status()
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000
        assertTrue(elapsedMs < 500, "event API took ${elapsedMs}ms while a tracking send hung")
        assertTrue(status.enabled)
        gate.complete(HistorySendResult(204))
        worker.join()
    }

    @Test
    fun `watch-time carries st et cmt, the closing ping adds final 1, one ATR follows`() = runBlocking {
        val h = Harness()
        h.service.onStart(vid, 100)
        h.drain()
        // The start ping is exactly the control's: ver, c, cpn - no cmt/rt/final.
        assertEquals(listOf("ver", "c", "cpn"), h.requests("start").single().params.map { it.name })
        assertEquals("Cg-visitor-test", h.requests("start").single().visitorData)
        h.tick(10); h.service.onProgress(vid, 10.0, "playing")
        h.tick(10); h.service.onProgress(vid, 20.0, "playing")
        h.service.onEnd(vid, 20.0, "skipped")
        h.drain()
        val wt = h.requests("watchtime")
        assertEquals(2, wt.size)
        assertEquals(listOf("ver", "c", "cpn", "st", "et", "cmt"), wt[0].params.map { it.name })
        assertEquals("20", wt[0].param("cmt"))
        assertNull(wt[0].param("final"))
        assertNull(wt[0].param("rt"))
        // final=1 belongs to the closing ping only.
        assertEquals("1", wt[1].param("final"))
        // Nothing new after the periodic ping: a zero-length marker, not a re-report.
        assertEquals("20", wt[1].param("st")); assertEquals("20", wt[1].param("et"))
        // ATR follows the first watch-time ping, once, carrying the cpn.
        val atr = h.requests("atr")
        assertEquals(1, atr.size)
        assertEquals("POST", atr[0].method)
        assertEquals(listOf("cpn"), atr[0].params.map { it.name })
        assertEquals("Cg-visitor-test", atr[0].visitorData)
    }

    @Test
    fun `pause gap is not counted, resume continues from the media position`() = runBlocking {
        val h = Harness()
        h.service.onStart(vid, 100)
        h.tick(10); h.service.onProgress(vid, 10.0, "playing")
        h.tick(1); h.service.onProgress(vid, 10.0, "paused")
        h.tick(60) // paused for a minute
        h.service.onProgress(vid, 10.0, "playing") // resume anchor
        h.tick(10); h.service.onProgress(vid, 20.0, "playing")
        h.service.onEnd(vid, 20.0, "skipped")
        h.drain()
        // Two media-continuous segments 0-10 and 10-20: the 60s pause adds
        // no media time and no gap, it just splits the ping.
        val pairs = h.requests("watchtime").map { it.param("st") to it.param("et") }
        assertEquals(listOf("0" to "10", "10" to "20"), pairs)
    }

    // ------------------------------------------------------------------
    // Final ping
    // ------------------------------------------------------------------

    @Test
    fun `completed play sends the full length ping`() = runBlocking {
        val h = Harness()
        h.service.onStart(vid, 100)
        h.tick(5); h.service.onProgress(vid, 5.0, "playing")
        h.service.onEnd(vid, 100.0, "completed")
        h.drain()
        val wt = h.requests("watchtime").last()
        assertEquals("100", wt.param("st"))
        assertEquals("100", wt.param("et"))
    }

    @Test
    fun `skipped play reports only what was really played`() = runBlocking {
        val h = Harness()
        h.service.onStart(vid, 100)
        h.tick(20); h.service.onProgress(vid, 20.0, "playing")
        h.service.onEnd(vid, 20.0, "skipped")
        h.drain()
        val wt = h.watchtimeSegments().last()
        assertEquals("0", wt.param("st"))
        assertEquals("20", wt.param("et"))
    }

    // ------------------------------------------------------------------
    // Duplicates / out-of-order
    // ------------------------------------------------------------------

    @Test
    fun `duplicate start does not reset ranges and duplicate end is a no-op`() = runBlocking {
        val h = Harness()
        h.service.onStart(vid, 100)
        h.tick(10); h.service.onProgress(vid, 10.0, "playing")
        h.service.onStart(vid, 100) // duplicate
        h.tick(10); h.service.onProgress(vid, 20.0, "playing")
        h.service.onEnd(vid, 20.0, "skipped")
        val second = h.service.onEnd(vid, 20.0, "skipped")
        assertTrue(second.accepted)
        assertEquals("no_session", second.reason)
        h.drain()
        val wt = h.watchtimeSegments().last()
        assertEquals("0", wt.param("st"))
        assertEquals("20", wt.param("et"))
    }

    @Test
    fun `progress before start adopts the session instead of dropping data`() = runBlocking {
        val h = Harness()
        h.tick(10); h.service.onProgress(vid, 10.0, "playing") // out of order
        h.service.onStart(vid, 100)                             // late length
        h.tick(15); h.service.onProgress(vid, 25.0, "playing")
        h.service.onEnd(vid, 25.0, "skipped")
        h.drain()
        val wt = h.requests("watchtime").last()
        assertEquals("10", wt.param("st"))
        assertEquals("25", wt.param("et"))
    }

    // ------------------------------------------------------------------
    // Timer fallback
    // ------------------------------------------------------------------

    @Test
    fun `watchdog finalizes a silent session with the last real position`() = runBlocking {
        val h = Harness(config = HistoryConfig(mode = HistoryMode.LIVE, sessionTimeoutSec = 60))
        h.service.onStart(vid, 100)
        h.tick(20); h.service.onProgress(vid, 20.0, "playing")
        h.tick(61)
        h.service.sweepSessions()
        h.drain()
        val wt = h.watchtimeSegments().last()
        assertEquals("0", wt.param("st"))
        assertEquals("20", wt.param("et"))
        assertEquals(0, h.service.status().activeSessions)
    }

    // ------------------------------------------------------------------
    // Queue
    // ------------------------------------------------------------------

    private fun req(kind: String, at: Long = 0) = HistoryRequest(
        kind = kind, method = "GET", url = "https://s.youtube.com/api/stats/$kind?docid=$vid",
        videoId = vid, cpn = "abcdefghijklmnop", createdAtMs = at,
    )

    @Test
    fun `queue survives a restart with attempts and backoff`() {
        val file = File(Files.createTempDirectory("queue").toFile(), "q.jsonl")
        val q1 = FileHistoryQueue(file, cap = 10, ttlMs = 3_600_000)
        val a = q1.enqueue(req("start"), nowMs = 1000)
        q1.enqueue(req("watchtime"), nowMs = 1000)
        q1.retry(a.id, atMs = 60_000, error = "http 429")
        val q2 = FileHistoryQueue(file, cap = 10, ttlMs = 3_600_000)
        assertNull(q2.nextDue(1000), "head must back off, not be overtaken")
        val due = q2.nextDue(60_000)
        assertNotNull(due)
        assertEquals(a.id, due.id)
        assertEquals(1, due.attempts)
        assertEquals("http 429", due.lastError)
    }

    @Test
    fun `queue is capped and expires old events`() {
        val file = File(Files.createTempDirectory("queue").toFile(), "q.jsonl")
        val q = FileHistoryQueue(file, cap = 3, ttlMs = 10_000)
        repeat(6) { q.enqueue(req("watchtime", at = 1000L + it), nowMs = 1000) }
        assertEquals(3, q.count())
        // The cap kept the NEWEST three (createdAt 1003..1005), so expiry
        // needs to be past their own TTL, not the dropped ones'.
        assertEquals(3, q.prune(nowMs = 1000 + 20_000))
        assertEquals(0, q.count())
    }

    // ------------------------------------------------------------------
    // Auth expiry / dry run
    // ------------------------------------------------------------------

    @Test
    fun `auth expiry pauses the queue and is exposed in status`() = runBlocking {
        val h = Harness()
        h.sendResult = { HistorySendResult(403, authExpired = true) }
        h.service.onStart(vid, 100)
        h.drain()
        assertTrue(h.service.status().authExpired)
        val calls = h.sent.size
        h.drain()
        assertEquals(calls, h.sent.size, "must not retry in a tight loop after auth expiry")
    }

    @Test
    fun `dry run builds requests but never sends`() = runBlocking {
        val h = Harness(config = HistoryConfig(mode = HistoryMode.DRY))
        h.service.onStart(vid, 100)
        h.tick(30); h.service.onProgress(vid, 30.0, "playing")
        h.service.onEnd(vid, 30.0, "skipped")
        h.drain()
        assertEquals(0, h.sent.size)
        assertEquals(0, h.queue.count())
    }

    @Test
    fun `feature off accepts nothing and queues nothing`() {
        val h = Harness(config = HistoryConfig(mode = HistoryMode.OFF))
        val ack = h.service.onStart(vid, 100)
        assertFalse(ack.accepted)
        assertEquals("disabled", ack.reason)
        assertEquals(0, h.queue.count())
    }

    // ------------------------------------------------------------------
    // Wire request against a recording endpoint
    // ------------------------------------------------------------------

    @Test
    fun `tracking request carries reference params and auth headers`() = runBlocking {
        val recorded = CopyOnWriteArrayList<Triple<String, String, Map<String, List<String>>>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/track") { exchange ->
            val headers = exchange.requestHeaders.entries.associate { it.key to it.value }
            recorded.add(
                Triple(
                    exchange.requestMethod,
                    exchange.requestURI.rawQuery ?: "",
                    headers,
                )
            )
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}/track?docid=$vid&len=100"
            val request = HistoryRequest(
                kind = "watchtime", method = "GET", url = base,
                params = listOf(
                    HistoryParam("ver", "2"),
                    HistoryParam("c", "WEB_REMIX"),
                    HistoryParam("cpn", "abcdefghijklmnop"),
                    HistoryParam("st", "0,10"),
                    HistoryParam("et", "10,20"),
                ),
                videoId = vid, cpn = "abcdefghijklmnop",
                visitorData = "Cg-wire-visitor", createdAtMs = 0,
            )
            val result = sendHistoryRequest(
                request,
                HistoryConfig(mode = HistoryMode.LIVE, requestTimeoutMs = 5000),
                cookie = "SAPISID=test-sapisid; SID=test-sid",
                http = HttpClient.newHttpClient(),
            )
            assertEquals(204, result.status)
            assertFalse(result.authExpired)
            val (method, query, headers) = recorded.single()
            assertEquals("GET", method)
            val params = query.split('&').associate {
                val (k, v) = it.split('=', limit = 2)
                k to URLDecoder.decode(v, Charsets.UTF_8)
            }
            assertEquals("2", params["ver"])
            assertEquals("WEB_REMIX", params["c"])
            assertEquals("abcdefghijklmnop", params["cpn"])
            assertEquals("0,10", params["st"])
            assertEquals("10,20", params["et"])
            assertEquals("100", params["len"]) // pre-existing URL param preserved
            assertTrue(headers.keys.any { it.equals("Authorization", ignoreCase = true) })
            val auth = headers.entries.first { it.key.equals("Authorization", ignoreCase = true) }
                .value.single()
            assertTrue(auth.startsWith("SAPISIDHASH "))
            // Browser auth uses SECONDS (10 digits), not milliseconds.
            val stamp = auth.removePrefix("SAPISIDHASH ").substringBefore('_').toLong()
            assertTrue(stamp in 1_000_000_000L..9_999_999_999L, "timestamp is not seconds: $stamp")
            assertEquals(
                listOf("Cg-wire-visitor"),
                headers.entries.first { it.key.equals("X-Goog-Visitor-Id", true) }.value,
            )
            assertEquals(listOf("0"), headers.entries.first { it.key.equals("X-Goog-AuthUser", true) }.value)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `appendParams never duplicates an existing name`() {
        val url = "https://music.youtube.com/a?ver=9&x=1"
        assertEquals(
            url,
            appendParams(url, listOf(HistoryParam("ver", "2"))),
        )
        assertEquals(
            "$url&cpn=abc",
            appendParams(url, listOf(HistoryParam("ver", "2"), HistoryParam("cpn", "abc"))),
        )
    }
}
