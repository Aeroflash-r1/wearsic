package com.wearsic.server

import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Offline integration tests over the real routing stack: exercises the health
 * endpoint, the auth interceptor, StatusPages error mapping, the stream rate
 * limiter, and the wildcard playlist-deletion contract — with a fake
 * YoutubeGateway so nothing touches the network.
 */
class ApiIntegrationTest {

    private class FakeGateway : YoutubeMetadataClient {
        override suspend fun search(query: String): List<TrackDto> = emptyList()
        override suspend fun streamTarget(videoId: String): StreamTarget? = null
        override suspend fun suggestions(prefix: String): List<String> = emptyList()
        override suspend fun related(videoId: String): List<TrackDto> = emptyList()
        override suspend fun searchAlbums(query: String): List<AlbumDto> = emptyList()
        override suspend fun playlistByUrl(url: String): PlaylistTracksResponse? = null
    }

    private class FakeLyricsProvider : LyricsProvider {
        override suspend fun fetch(query: LyricsQuery): LyricsFetchResult =
            LyricsFetchResult.NotAvailable
    }

    private fun withServer(
        apiKey: String? = null,
        healthMeter: ExtractionHealthMeter? = null,
        lyricsService: LyricsService = LyricsService(FakeLyricsProvider()),
        gateway: YoutubeMetadataClient = FakeGateway(),
        metadataSource: MetadataSource? = null,
        aiReranker: AiReRanker? = null,
        block: suspend ApplicationTestBuilder.() -> Unit,
    ) = testApplication {
        val dbFile = Files.createTempFile("wearsic-test", ".db").toFile().apply { deleteOnExit() }
        val database = Database(dbFile.absolutePath)
        val orchestrator = MetadataSearchOrchestrator(
            metadata = metadataSource ?: object : MetadataSource {
                override suspend fun searchSongs(query: String, limit: Int) = emptyList<YtmTrack>()
                override fun toTrackDto(track: YtmTrack) = TrackDto(track.videoId, "t", "u")
            },
            youtube = gateway,
        )
        val transcoder = Transcoder(
            client = io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO),
            availability = false,
        )
        val audioProxy = AudioProxy(gateway, io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO), transcoder)

        application {
            // module() installs ContentNegotiation itself — do not duplicate it here.
            module(
                gateway, database, audioProxy, apiKey, orchestrator, transcoder, healthMeter,
                lyricsService = lyricsService,
                aiReRankerOverride = aiReranker,
            )
        }
        block()
    }

    // ---------------- Readiness ----------------

    @Test
    fun `ready endpoint is public but minimal without the api key`() = withServer(apiKey = "secret") {
        val unauth = client.get("/ready")
        assertEquals(HttpStatusCode.OK, unauth.status)
        val unauthBody = Json.parseToJsonElement(unauth.bodyAsText()).jsonObject
        // Readiness only: the component breakdown is diagnostics.
        assertTrue(unauthBody.containsKey("ready"), unauth.bodyAsText())
        assertTrue(!unauthBody.containsKey("database"), unauth.bodyAsText())
        assertTrue(!unauthBody.containsKey("extractor"), unauth.bodyAsText())
        assertTrue(!unauthBody.containsKey("transcoder"), unauth.bodyAsText())
        assertTrue(!unauth.bodyAsText().contains("secret"))

        val authed = client.get("/ready") { header("X-Wearsic-Key", "secret") }
        assertEquals(HttpStatusCode.OK, authed.status)
        val body = authed.bodyAsText()
        assertTrue(body.contains("\"ready\":true"), body)
        assertTrue(body.contains("\"database\":true"), body)
        assertTrue(body.contains("\"extractor\":true"), body)
        assertTrue(body.contains("\"engineVersion\":"), body)
        // The API key must never appear in any observability output.
        assertTrue(!body.contains("secret"), body)
    }

    @Test
    fun `ready endpoint does not require the api key`() = withServer(apiKey = "secret") {
        // Monitoring probes (like /health) stay usable without auth.
        assertEquals(HttpStatusCode.OK, client.get("/ready").status)
    }

    @Test
    fun `health exposes extraction timestamps only to authenticated callers`() =
        withServer(apiKey = "secret", healthMeter = ExtractionHealthMeter().apply { recordSuccess() }) {
            val body = client.get("/health") { header("X-Wearsic-Key", "secret") }.bodyAsText()
            assertTrue(body.contains("\"lastSuccessAtMillis\":"), body)
            assertTrue(body.contains("\"lastFailureAtMillis\":"), body)
            assertTrue(body.contains("\"extraction\":{"), body)
            assertTrue(!body.contains("secret"), body)
        }

    @Test
    fun `unauthenticated health is minimal and hides operational diagnostics`() =
        withServer(apiKey = "secret", healthMeter = ExtractionHealthMeter().apply { recordFailure("boom") }) {
            val body = Json.parseToJsonElement(client.get("/health").bodyAsText()).jsonObject
            assertEquals("ok", body["status"]!!.jsonPrimitive.content)
            // Diagnostics stay behind the key.
            assertTrue(!body.containsKey("extraction"), body.toString())
            assertTrue(!body.containsKey("update"), body.toString())
            assertTrue(!body.containsKey("transcoderAvailable"), body.toString())
            assertTrue(!body.containsKey("canaryHealthy"), body.toString())
            assertTrue(!body.containsKey("crashCount"), body.toString())
        }

    // ---------------- Health ----------------

    @Test
    fun `diag is public when no API key is configured and reports latency percentiles`() = withServer {
        // /diag is the performance surface: with no API key configured (the
        // open-server mode) it must answer like /health and carry the latency
        // map the client and `wearsic doctor` read.
        val resp = client.get("/diag")
        assertEquals(HttpStatusCode.OK, resp.status)
        val body = Json.parseToJsonElement(resp.bodyAsText()).jsonObject
        assertTrue(body.containsKey("latency"), resp.bodyAsText())
        assertTrue(body.containsKey("upstreamOpenRangeRefusals"), resp.bodyAsText())
    }

    @Test
    fun `album resolve is authenticated and validates the video id`() = withServer(apiKey = "secret") {
        // Without the key: 401 (the whole /api tree is protected).
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/albums/resolve?v=abc123abc12").status)
        // Malformed id: 400, not a network call.
        val bad = client.get("/api/albums/resolve?v=tooshort") {
            header("X-Wearsic-Key", "secret")
        }
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        // Valid id against the stub orchestrator: 200 with a null album.
        val ok = client.get("/api/albums/resolve?v=abc123abc12&t=Song&a=Artist") {
            header("X-Wearsic-Key", "secret")
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        assertTrue(ok.bodyAsText().contains("\"album\":null"), ok.bodyAsText())
    }

    @Test
    fun `lyrics endpoint is authenticated, validates inputs, and answers`() = withServer(apiKey = "secret") {
        // Missing auth -> 401.
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/lyrics?v=abc123abc12&t=Song&a=Artist").status,
        )
        // Invalid video id -> 400.
        val bad = client.get("/api/lyrics?v=tooshort&t=Song&a=Artist") {
            header("X-Wearsic-Key", "secret")
        }
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        // Valid request against the stub (unavailable) service -> 200 + shape.
        val ok = client.get("/api/lyrics?v=abc123abc12&t=Song&a=Artist&d=240000") {
            header("X-Wearsic-Key", "secret")
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        val body = ok.bodyAsText()
        assertTrue(body.contains("\"mode\":\"unavailable\""), body)
        assertTrue(body.contains("\"lines\":[]"), body)
    }

    @Test
    fun `lyrics service shapes a synced response through the route`() = withServer(
        apiKey = "secret",
        lyricsService = LyricsService(
            object : LyricsProvider {
                override suspend fun fetch(query: LyricsQuery): LyricsFetchResult =
                    LyricsFetchResult.Synced("[00:01.00]hello\n[00:02.00]world\n", "test")
            },
        ),
    ) {
        val ok = client.get("/api/lyrics?v=abc123abc12&t=Song&a=Artist&d=240000") {
            header("X-Wearsic-Key", "secret")
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        val body = ok.bodyAsText()
        assertTrue(body.contains("\"mode\":\"synced\""), body)
        assertTrue(body.contains("\"timeMs\":1000"), body)
        assertTrue(body.contains("\"text\":\"hello\""), body)
    }

    @Test
    fun `health is public and reports version to authenticated callers`() = withServer(apiKey = "secret") {
        val unauth = client.get("/health")
        assertEquals(HttpStatusCode.OK, unauth.status)
        val unauthBody = Json.parseToJsonElement(unauth.bodyAsText()).jsonObject
        assertEquals("ok", unauthBody["status"]!!.jsonPrimitive.content)
        assertTrue(!unauthBody.containsKey("version"), unauth.bodyAsText())

        val resp = client.get("/health") { header("X-Wearsic-Key", "secret") }
        assertEquals(HttpStatusCode.OK, resp.status)
        val body = Json.parseToJsonElement(resp.bodyAsText()).jsonObject
        assertEquals("ok", body["status"]!!.jsonPrimitive.content)
        assertEquals(ServerVersion.VERSION, body["version"]!!.jsonPrimitive.content)
    }

    @Test
    fun `dashboard is gated when an api key is configured`() = withServer(apiKey = "secret") {
        assertEquals(HttpStatusCode.Unauthorized, client.get("/").status)
        val authed = client.get("/") { header("X-Wearsic-Key", "secret") }
        assertEquals(HttpStatusCode.OK, authed.status)
        assertTrue(authed.bodyAsText().contains("<title>Wearsic Engine</title>"))
    }

    // ---------------- Auth ----------------

    @Test
    fun `api rejects missing key with 401 and JSON error`() = withServer(apiKey = "secret") {
        val resp = client.get("/api/favorites")
        assertEquals(HttpStatusCode.Unauthorized, resp.status)
        assertTrue(resp.bodyAsText().contains("API key"))
    }

    @Test
    fun `api rejects wrong key with 401`() = withServer(apiKey = "secret") {
        val resp = client.get("/api/favorites") { header("X-Wearsic-Key", "wrong") }
        assertEquals(HttpStatusCode.Unauthorized, resp.status)
    }

    @Test
    fun `api accepts correct key`() = withServer(apiKey = "secret") {
        val resp = client.get("/api/favorites") { header("X-Wearsic-Key", "secret") }
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals("[]", resp.bodyAsText())
    }

    @Test
    fun `api accepts bearer token`() = withServer(apiKey = "secret") {
        val resp = client.get("/api/favorites") { header(HttpHeaders.Authorization, "Bearer secret") }
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals("[]", resp.bodyAsText())
    }

    @Test
    fun `open server works without any key`() = withServer(apiKey = null) {
        val resp = client.get("/api/favorites")
        assertEquals(HttpStatusCode.OK, resp.status)
    }

    @Test
    fun `auth interceptor covers every protected route and method`() = withServer(apiKey = "secret") {
        val protectedPaths = listOf(
            "/api/search?q=test",
            "/api/suggestions?q=test",
            "/api/related/abc123",
            "/api/search/albums?q=test",
            "/api/playlist?url=abc",
            "/api/stream/abc123",
            "/api/prewarm/abc123",
            "/api/favorites",
            "/api/playlists",
            "/api/config/youtube-cookie",
        )
        // A wrong key must be refused on EVERY protected route — but once the
        // brute-force throttle (10 burst per peer) is exhausted, the refusal
        // becomes a 429 + Retry-After rather than a 401. Both prove the
        // interceptor blocked the request; a 200 would be a leak.
        for (path in protectedPaths) {
            val resp = client.get(path) { header("X-Wearsic-Key", "wrong") }
            assertTrue(
                resp.status == HttpStatusCode.Unauthorized || resp.status == HttpStatusCode.TooManyRequests,
                "expected 401 or 429 for $path, got ${resp.status}",
            )
        }
        // Mutations too — POST/DELETE must never bypass the interceptor.
        val post = client.post("/api/favorites") {
            header("X-Wearsic-Key", "wrong")
            contentType(ContentType.Application.Json)
            setBody("""{"videoId":"v1","title":"t","uploader":"u","durationMs":100}""")
        }
        assertTrue(post.status == HttpStatusCode.Unauthorized || post.status == HttpStatusCode.TooManyRequests)
        val del = client.delete("/api/favorites/v1") { header("X-Wearsic-Key", "wrong") }
        assertTrue(del.status == HttpStatusCode.Unauthorized || del.status == HttpStatusCode.TooManyRequests)
    }

    @Test
    fun `health redacts urls and query fragments from extraction errors`() =
        withServer(
            apiKey = "secret",
            healthMeter = ExtractionHealthMeter().apply {
                recordFailure("search failed: https://example.com/watch?v=xyz&q=secret")
            },
        ) {
            val body = client.get("/health") { header("X-Wearsic-Key", "secret") }.bodyAsText()
            assertTrue(!body.contains("example.com"), body)
            assertTrue(!body.contains("v=xyz"), body)
            assertTrue(body.contains("[url]"), body)
        }

    // ---------------- Error mapping ----------------

    @Test
    fun `malformed JSON body returns 400 JSON error not 500`() = withServer {
        val resp = client.post("/api/favorites") {
            contentType(ContentType.Application.Json)
            setBody("{ not valid json")
        }
        assertEquals(HttpStatusCode.BadRequest, resp.status, "body: ${resp.bodyAsText()}")
        val body = Json.parseToJsonElement(resp.bodyAsText()).jsonObject
        assertTrue(body.containsKey("error"), "error body must be JSON, got: ${resp.bodyAsText()}")
    }

    @Test
    fun `unknown route returns 404 JSON error without reflecting the request uri`() = withServer {
        val resp = client.get("/api/definitely-not-a-route?token=super-secret")
        assertEquals(HttpStatusCode.NotFound, resp.status)
        val body = resp.bodyAsText()
        assertTrue(body.contains("error"), body)
        assertTrue(body.contains("Endpoint not found"), body)
        // The URI is caller-controlled: never echo it back.
        assertTrue(!body.contains("definitely-not-a-route"), body)
        assertTrue(!body.contains("super-secret"), body)
    }

    @Test
    fun `stream for unresolvable id returns a 404 error response`() = withServer {
        val resp = client.get("/api/stream/nonexistent0")
        assertEquals(HttpStatusCode.NotFound, resp.status)
        // The route's own ErrorResponse takes precedence; the StatusPages
        // fallback text ("Endpoint not found") is acceptable when the framework
        // short-circuits, so only the status is asserted strictly here.
        assertTrue(resp.bodyAsText().isNotEmpty(), "404 must carry a body")
    }

    // ---------------- Rate limiting ----------------

    @Test
    fun `stream endpoint rate-limits after the burst is exhausted`() = withServer {
        var limited = false
        // Burst capacity is 60 (raised from 12: a song with a few seeks plus a
        // retry after an aborted range could exhaust the old bucket during
        // ordinary playback and throttle the user's own stream). 80 rapid
        // requests must still trip it — and the throttle is a 429 with
        // Retry-After, not a 503 (the app auto-retries 503, which under
        // contention amplifies load; it honors 429's Retry-After instead).
        repeat(80) { i ->
            val resp = client.get("/api/stream/video-$i")
            if (resp.status == HttpStatusCode.TooManyRequests) {
                limited = true
                assertTrue(resp.headers.contains("Retry-After"), "429 must carry Retry-After")
            } else {
                assertEquals(HttpStatusCode.NotFound, resp.status, "non-throttled response must be normal")
            }
        }
        assertTrue(limited, "expected at least one 429 rate-limit response after 80 rapid stream requests")
    }

    @Test
    fun `diag is gated behind the API key when configured`() = withServer(apiKey = "secret") {
        val unauth = client.get("/diag")
        assertEquals(HttpStatusCode.Unauthorized, unauth.status)

        val authed = client.get("/diag") { header("X-Wearsic-Key", "secret") }
        assertEquals(HttpStatusCode.OK, authed.status)
        assertTrue(authed.bodyAsText().contains("latency"), authed.bodyAsText())
    }

    @Test
    fun `diag stays public when no API key is configured`() = withServer {
        val resp = client.get("/diag")
        assertEquals(HttpStatusCode.OK, resp.status)
    }

    @Test
    fun `failed auth attempts are throttled per peer`() = withServer(apiKey = "test-key") {        // A wrong key is a 401 for the first few attempts, then a 429 with
        // Retry-After once the brute-force bucket (10 burst) is exhausted —
        // a bad key must never be a free, unthrottled oracle.
        var saw401 = false
        var saw429 = false
        repeat(14) {
            val resp = client.get("/api/search?q=coldplay") {
                header("X-Wearsic-Key", "wrong-key-000")
            }
            when (resp.status) {
                HttpStatusCode.Unauthorized -> saw401 = true
                HttpStatusCode.TooManyRequests -> {
                    saw429 = true
                    assertTrue(resp.headers.contains("Retry-After"))
                }
                else -> error("unexpected status ${resp.status}")
            }
        }
        assertTrue(saw401, "the first bad keys must be 401")
        assertTrue(saw429, "repeated bad keys must eventually be throttled with 429")
    }

    // ---------------- Favorites / playlists over HTTP ----------------

    @Test
    fun `favorite POST-GET-DELETE round trip over HTTP`() = withServer {
        val post = client.post("/api/favorites") {
            contentType(ContentType.Application.Json)
            header("X-Wearsic-Key", "")
            setBody("""{"videoId":"v1","title":"T","uploader":"A","durationMs":1000}""")
        }
        assertEquals(HttpStatusCode.Created, post.status)

        val list = client.get("/api/favorites")
        assertEquals(1, Json.parseToJsonElement(list.bodyAsText()).jsonArray.size)

        val del = client.delete("/api/favorites/v1")
        assertEquals(HttpStatusCode.NoContent, del.status)
        assertEquals("[]", client.get("/api/favorites").bodyAsText())
    }

    @Test
    fun `DELETE playlist tracks rejects the wildcard sentinel over HTTP`() = withServer {
        val created = client.post("/api/playlists") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Temp"}""")
        }
        val id = Json.parseToJsonElement(created.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content

        client.post("/api/playlists/$id/tracks") {
            contentType(ContentType.Application.Json)
            setBody("""{"videoId":"v1","title":"T","uploader":"A","durationMs":1}""")
        }

        // "*" is the internal delete-the-whole-playlist sentinel. The API must
        // never expose it: a single-track delete cannot erase the playlist.
        val del = client.delete("/api/playlists/$id/tracks/*")
        assertEquals(HttpStatusCode.BadRequest, del.status)

        val detail = Json.parseToJsonElement(client.get("/api/playlists/$id").bodyAsText()).jsonObject
        assertEquals(1, detail["tracks"]!!.jsonArray.size, "the playlist must still exist with its track")

        // Deleting the real track still works.
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/playlists/$id/tracks/v1").status)
    }

    @Test
    fun `playlist without url parameter returns 400`() = withServer {
        val resp = client.get("/api/playlist")
        assertEquals(HttpStatusCode.BadRequest, resp.status)
    }

    // ---------------- AI playlist ----------------

    private class CatalogMetadata : MetadataSource {
        override suspend fun searchSongs(query: String, limit: Int): List<YtmTrack> =
            (1..limit).map { i ->
                YtmTrack(
                    videoId = "song%07d".format(i),
                    title = "Chill song $i",
                    artist = "Artist $i",
                    durationMs = 180_000L,
                )
            }

        override fun toTrackDto(track: YtmTrack) = TrackDto(
            videoId = track.videoId,
            title = track.title ?: "Unknown",
            uploader = track.artist ?: "Unknown",
            durationMs = track.durationMs ?: 0L,
        )
    }

    @Test
    fun `AI playlist works without listening history and persists tracks`() =
        withServer(metadataSource = CatalogMetadata()) {
            val created = client.post("/api/ai/playlist") {
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Evening","genres":["chill"],"seedTrackIds":[],"limit":5}""")
            }
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val body = Json.parseToJsonElement(created.bodyAsText()).jsonObject
            assertEquals(5, body["tracks"]!!.jsonArray.size)
            assertEquals(false, body["aiUsed"]!!.jsonPrimitive.content.toBoolean())

            val playlists = Json.parseToJsonElement(client.get("/api/playlists").bodyAsText()).jsonArray
            assertEquals(1, playlists.size)
            val id = playlists[0].jsonObject["id"]!!.jsonPrimitive.content
            val detail = Json.parseToJsonElement(client.get("/api/playlists/$id").bodyAsText()).jsonObject
            assertEquals(5, detail["tracks"]!!.jsonArray.size)
        }

    @Test
    fun `AI playlist reports actual provider success and failure accurately`() {
        val catalog = CatalogMetadata()
        val tracks = (1..20).map { i ->
            TrackDto("song%07d".format(i), "Song $i", "Artist $i")
        }
        val successReranker = AiReRanker(
            apiKey = "provider-secret",
            throttleMs = 0,
            postChat = { _, _, _ ->
                200 to """{"choices":[{"message":{"role":"assistant","content":"${tracks[1].videoId}"}}]}"""
            },
        )
        withServer(metadataSource = catalog, aiReranker = successReranker) {
            val response = client.post("/api/ai/playlist") {
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Ranked","genres":["chill"],"limit":5}""")
            }
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("true", body["aiUsed"]!!.jsonPrimitive.content)
            assertEquals(tracks[1].videoId, body["tracks"]!!.jsonArray.first().jsonObject["videoId"]!!.jsonPrimitive.content)
        }

        val failedReranker = AiReRanker(
            apiKey = "provider-secret",
            throttleMs = 0,
            postChat = { _, _, _ -> 503 to "unavailable" },
        )
        withServer(metadataSource = catalog, aiReranker = failedReranker) {
            val response = client.post("/api/ai/playlist") {
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Fallback","genres":["chill"],"limit":5}""")
            }
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("false", body["aiUsed"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `AI playlist validates name and reports an exhausted catalog`() = withServer {
        val blank = client.post("/api/ai/playlist") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":"  "}""")
        }
        assertEquals(HttpStatusCode.BadRequest, blank.status)

        val missing = client.post("/api/ai/playlist") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Empty","genres":["chill"]}""")
        }
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertTrue(missing.bodyAsText().contains("No songs found"), missing.bodyAsText())
    }

    // ---------------- Cookie config (must never echo the value; never writable in open mode) ----------------

    @Test
    fun `cookie config endpoints never expose the cookie value`() = withServer(apiKey = "secret") {
        val set = client.post("/api/config/youtube-cookie") {
            contentType(ContentType.Application.Json)
            header("X-Wearsic-Key", "secret")
            setBody("""{"cookie":"SID=REDACTED; HSID=REDACTED"}""")
        }
        assertEquals(HttpStatusCode.OK, set.status)
        val body = set.bodyAsText()
        assertTrue(body.contains("\"hasCookie\":true"), body)
        assertTrue(!body.contains("SID"), "cookie value must never be echoed: $body")

        val status = client.get("/api/config/youtube-cookie") { header("X-Wearsic-Key", "secret") }.bodyAsText()
        assertTrue(!status.contains("SID"), "cookie value must never be echoed: $status")
    }

    @Test
    fun `cookie config is refused on an open (keyless) server`() = withServer {
        // SECURITY: the YouTube cookie is account credential material — an
        // open server (no WEARSIC_API_KEY, everything anonymous by design)
        // must never let any device write (or even check) it.
        val post = client.post("/api/config/youtube-cookie") {
            contentType(ContentType.Application.Json)
            setBody("""{"cookie":"SID=REDACTED"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, post.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/config/youtube-cookie").status)
    }
}
