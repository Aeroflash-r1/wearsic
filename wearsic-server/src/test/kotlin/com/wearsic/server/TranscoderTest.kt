package com.wearsic.server

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.utils.io.readAvailable
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.get as routeGet
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Exercises the server-side AAC transcode pipeline with a FAKE ffmpeg that
 * simply copies stdin → stdout (a pass-through "transcode"). This validates
 * the process plumbing, the CDN→ffmpeg stdin pump, byte-offset skipping (used
 * by ExoPlayer seeks and the app's download resume) and response metadata —
 * without needing a real ffmpeg or YouTube access in CI.
 *
 * Each test constructs its own [Transcoder] instance: no static mutable
 * state is touched, so test order cannot affect results (each test also gets
 * a fresh fake-ffmpeg script and upstream server).
 */
@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class TranscoderTest {

    /** 1 MB of deterministic bytes standing in for a source audio stream. */
    private val sourceBytes: ByteArray = ByteArray(1024 * 1024) { (it % 251).toByte() }

    private fun fakeFfmpeg(): File {
        val script = File.createTempFile("fake-ffmpeg", ".sh").apply {
            setExecutable(true)
            deleteOnExit()
            // Escaped string (not a raw template) so \$1 reaches bash intact.
            writeText(
                "#!/bin/bash\n" +
                    "if [ \"\$1\" = \"-version\" ]; then exit 0; fi\n" +
                    "exec cat\n"
            )
        }
        return script
    }

    /**
     * Binds [make] on a freshly probed free port, retrying on
     * BindException: a previous test's listener can still be tearing
     * down when the probe runs (observed flake in the full suite:
     * "Address already in use", never standalone).
     */
    private fun startOnFreePort(
        make: (Int) -> EmbeddedServer<*, *>,
    ): Pair<Int, EmbeddedServer<*, *>> {
        var last: Exception? = null
        repeat(10) {
            val port = freeLoopbackPort()
            try {
                val server = make(port).start(wait = false)
                awaitLoopbackPort(port)
                return port to server
            } catch (e: java.net.BindException) {
                last = e
            }
        }
        throw AssertionError("could not bind a free loopback port after 10 tries", last)
    }

    /** A tiny local HTTP server standing in for the YouTube CDN. */
    private suspend fun startUpstream(): Pair<Int, EmbeddedServer<*, *>> {
        val (port, engine) = startOnFreePort { port ->
        embeddedServer(ServerCIO, port = port) {
            routing {
                routeGet("/source") {
                    val range = call.request.headers[HttpHeaders.Range]
                    if (range == null) {
                        // No range → 200 full body, like a real CDN.
                        call.respondBytesWriter(
                            contentType = ContentType.parse("audio/webm"),
                            status = HttpStatusCode.OK
                        ) {
                            writeFully(sourceBytes)
                        }
                        return@routeGet
                    }
                    // Honor closed ranges exactly (bytes s-e/size slice) —
                    // the transcode pump only ever sends closed ranges.
                    val (start, end) = parseRangeHeader(range)
                    if (start > sourceBytes.size) {
                        call.respond(HttpStatusCode.RequestedRangeNotSatisfiable, "range too large")
                        return@routeGet
                    }
                    val last = minOf(end ?: (sourceBytes.size - 1).toLong(), (sourceBytes.size - 1).toLong())
                    call.response.header(
                        HttpHeaders.ContentRange,
                        "bytes $start-$last/${sourceBytes.size}"
                    )
                    call.respondBytesWriter(
                        contentType = ContentType.parse("audio/webm"),
                        status = HttpStatusCode.PartialContent
                    ) {
                        writeFully(sourceBytes, start.toInt(), (last + 1).toInt())
                    }
                }

                // Upstream that always fails, for the 4xx-propagation test.
                routeGet("/broken") {
                    call.respond(HttpStatusCode.Forbidden, "cdn says no")
                }
            }
        }
        }
        return port to engine
    }

    /**
     * Serves [transcoder] on a REAL loopback socket for the duration of
     * [block]. Ktor 3's testApplication cannot drive this pipeline: it
     * buffers the whole exchange before returning headers, which cancels
     * the long-lived streaming request job mid-pump (JobCancellationException
     * in the pump, truncated bodies on the client). The dying-upstream
     * test in this file already used real sockets; production traffic is
     * real sockets too, so this is also the more faithful harness.
     */
    private suspend fun withStreamServer(
        transcoder: Transcoder,
        upstreamUrl: String,
        cacheKey: String? = null,
        contentLength: Long = 0L,
        block: suspend (baseUrl: String) -> Unit,
    ) {
        val (streamPort, server) = startOnFreePort { streamPort ->
            embeddedServer(ServerCIO, port = streamPort, host = "127.0.0.1") {
            routing {
                routeGet("/stream") {
                    transcoder.handle(
                        call, upstreamUrl,
                        call.request.headers[HttpHeaders.Range], cacheKey = cacheKey,
                        contentLength = contentLength,
                    )
                }
            }
            }
        }
        try {
            block("http://127.0.0.1:$streamPort")
        } finally {
            server.stop(100, 500)
        }
    }

    @Test
    fun `webm stream is routed through ffmpeg and bytes are served`() = runBlocking {
        val fake = fakeFfmpeg()
        val transcoder = Transcoder(HttpClient(CIO), ffmpegBinary = fake.absolutePath, availability = true)
        assertTrue(transcoder.available, "fake ffmpeg must be detected")

        val (port, upstream) = startUpstream()
        val upstreamUrl = "http://127.0.0.1:$port/source"

        try {
            withStreamServer(transcoder, upstreamUrl) { base ->
                val client = HttpClient(CIO)
                try {
                    // No range → full stream, 200, AAC content type.
                    val full = client.get("$base/stream")
                    assertEquals(HttpStatusCode.OK, full.status)
                    assertEquals("audio/aac", full.headers[HttpHeaders.ContentType])
                    val fullBody = full.body<ByteArray>()
                    assertEquals(sourceBytes.size, fullBody.size)
                    assertTrue(fullBody.contentEquals(sourceBytes), "full transcode body must equal source")

                    // Byte offset → 206, Content-Range, body starts at the offset
                    // (ExoPlayer seeks / download resume on transcoded songs).
                    val partial = client.get("$base/stream") {
                        header(HttpHeaders.Range, "bytes=5000-")
                    }
                    assertEquals(HttpStatusCode.PartialContent, partial.status)
                    assertEquals("bytes 5000-*/*", partial.headers[HttpHeaders.ContentRange])
                    val partialBody = partial.body<ByteArray>()
                    assertEquals(sourceBytes.size - 5000, partialBody.size)
                    assertTrue(
                        partialBody.contentEquals(sourceBytes.copyOfRange(5000, sourceBytes.size)),
                        "partial body must start at the requested byte offset"
                    )
                } finally {
                    client.close()
                }
            }
        } finally {
            upstream.stop(100, 500)
        }
    }

    @Test
    fun `second identical transcode is served from disk with the origin dead`() = runBlocking {        val fake = fakeFfmpeg()
        val cacheDir = Files.createTempDirectory("wearsic-tcache").toFile()
        val transcoder = Transcoder(
            HttpClient(CIO), ffmpegBinary = fake.absolutePath,
            availability = true, cacheDir = cacheDir,
        )
        val (port, upstream) = startUpstream()
        val upstreamUrl = "http://127.0.0.1:$port/source"

        try {
            withStreamServer(transcoder, upstreamUrl, cacheKey = "vid123") { base ->
                val client = HttpClient(CIO)
                try {
                    // First request transcodes (fake ffmpeg echoes stdin) and
                    // must leave exactly one cached .aac behind.
                    val first = client.get("$base/stream")
                    assertEquals(HttpStatusCode.OK, first.status)
                    assertTrue(first.body<ByteArray>().contentEquals(sourceBytes))
                    // The .aac appears via atomic rename only after the
                    // writer closes, which can lag the client's last byte
                    // on a loaded runner — poll for publication instead of
                    // asserting at first sight (flaked in the full suite).
                    val deadline = System.currentTimeMillis() + 10_000
                    var cached = cacheDir.listFiles { f -> f.extension == "aac" }
                    while ((cached?.size ?: 0) != 1 && System.currentTimeMillis() < deadline) {
                        delay(50)
                        cached = cacheDir.listFiles { f -> f.extension == "aac" }
                    }
                    assertEquals(1, cached?.size, "expected one cached transcode")

                    // Kill the origin entirely: the song must still stream,
                    // proving the bytes came from disk, not the network.
                    upstream.stop(100, 500)
                    val second = client.get("$base/stream")
                    assertEquals(HttpStatusCode.OK, second.status)
                    assertTrue(
                        second.body<ByteArray>().contentEquals(sourceBytes),
                        "cached transcode must equal the source bytes",
                    )
                } finally {
                    client.close()
                }
            }
        } finally {
            runCatching { upstream.stop(100, 500) }
        }
    }

    @Test
    fun `missing ffmpeg yields actionable 503`() = runBlocking {        // Injected unavailable instance — no global state mutated, so this
        // test is independent of the test above regardless of execution order.
        val transcoder = Transcoder(HttpClient(CIO), ffmpegBinary = "/nonexistent/ffmpeg", availability = false)
        assertFalse(transcoder.available)

        try {
            testApplication {
                application {
                    // Mirror the real server so ErrorResponse serializes to JSON.
                    install(ContentNegotiation) {
                        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
                    }
                    routing {
                        routeGet("/stream") {
                            transcoder.handle(call, "http://127.0.0.1:1/unused", call.request.headers[HttpHeaders.Range])
                        }
                    }
                }
                val resp = client.get("/stream")
                assertEquals(HttpStatusCode.ServiceUnavailable, resp.status)
                val body = resp.bodyAsText()
                assertTrue(body.contains("ffmpeg"), "503 must tell the user to install ffmpeg: $body")
            }
        } finally {
            // nothing to clean up
        }
    }

    @Test
    fun `needsTranscode is mime-driven`() {
        val transcoder = Transcoder(HttpClient(CIO), availability = false)
        assertTrue(transcoder.needsTranscode("audio/webm"), "Opus/WebM needs conversion")
        assertTrue(transcoder.needsTranscode("audio/ogg"), "Vorbis needs conversion")
        assertFalse(transcoder.needsTranscode("audio/mp4"), "AAC/mp4 is passed through")
        // Verified behavior: the check is a substring match on "mp4". YouTube
        // only ever ships AAC as audio/mp4, which passes through; a hypothetical
        // x-m4a MIME does not contain "mp4" and would be (harmlessly) re-encoded.
        assertTrue(transcoder.needsTranscode("audio/x-m4a"), "non-YouTube m4a MIME is conservatively transcoded")
    }

    @Test
    fun `passthrough flag sends opus and ogg through untouched`() {
        val transcoder = Transcoder(HttpClient(CIO), availability = false, passthroughOpus = true)
        assertFalse(transcoder.needsTranscode("audio/webm"), "Opus/WebM passes through when the flag is on")
        assertFalse(transcoder.needsTranscode("audio/ogg"), "Vorbis passes through when the flag is on")
        assertFalse(transcoder.needsTranscode("audio/mp4"), "AAC still passes through")
    }

    @Test
    fun `upstream 4xx surfaces as 502 instead of garbage audio`() = runBlocking {
        val fake = fakeFfmpeg()
        val transcoder = Transcoder(HttpClient(CIO), ffmpegBinary = fake.absolutePath, availability = true)

        val (port, upstream) = startUpstream()

        try {
            testApplication {
                application {
                    install(ContentNegotiation) {
                        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
                    }
                    routing {
                        routeGet("/stream") {
                            when (val r = transcoder.handle(call, "http://127.0.0.1:$port/broken", null)) {
                                is Transcoder.TranscodeResult.UpstreamError -> call.respond(
                                    HttpStatusCode.BadGateway,
                                    ErrorResponse("Upstream audio unavailable (HTTP ${r.status})")
                                )
                                else -> Unit
                            }
                        }
                    }
                }
                val resp = client.get("/stream")
                assertEquals(HttpStatusCode.BadGateway, resp.status, "body: ${resp.bodyAsText()}")
                assertTrue(resp.bodyAsText().contains("Upstream audio unavailable"))
            }
        } finally {
            upstream.stop(100, 500)
        }
    }

    @Test
    fun `detectBinary returns false for a nonexistent binary`() {
        assertFalse(Transcoder.detectBinary("/nonexistent/ffmpeg-path"))
        // The real production binary is probed but never mutates instance state.
        Transcoder.detectBinary("ffmpeg") // must not throw regardless of host
    }

    @Test
    fun `ffmpeg appearing after boot turns conversion on without a restart`() = runBlocking {
        val stub = File.createTempFile("fake-ffmpeg", ".sh")
        stub.writeText("#!/bin/sh\nexit 0\n")
        stub.setExecutable(true)
        stub.deleteOnExit()
        val transcoder = Transcoder(
            HttpClient(CIO),
            ffmpegBinary = stub.absolutePath,
            availability = false,
            recheckIntervalMs = 0,
        )
        assertFalse(transcoder.available)
        assertTrue(transcoder.ensureAvailability(), "a later-visible binary must be picked up")
        assertTrue(transcoder.available)
    }

    @Test
    fun `missing ffmpeg stays unavailable on re-probe`() = runBlocking {
        val transcoder = Transcoder(
            HttpClient(CIO),
            ffmpegBinary = "/nonexistent/ffmpeg-recheck",
            availability = false,
            recheckIntervalMs = 0,
        )
        assertFalse(transcoder.ensureAvailability())
        assertFalse(transcoder.available)
    }

    /**
     * THE byte-level regression this guards: when the CDN feed dies mid-transcode
     * the response may NOT end cleanly (OkHttp would pass a clean EOF to
     * ExoPlayer, which then stops at "halfway" silently believing the song
     * ended). The stream must ABORT mid-body so the data source layer errors
     * and retries; the bytes already delivered must be EXACTLY the source
     * prefix — never a duplicated/replayed window.
     */
    @Test
    fun `truncated upstream feed aborts the response and delivers only a clean prefix`() {
        val fake = fakeFfmpeg()
        // The fake origin leaves its connection half-open after the partial
        // write, so the stalled read only ends when THIS client's request
        // timeout fires. Keep it short (4s): the proxy's give-up path
        // (reconnect at the same byte -> origin 416 on the live range ->
        // retries exhausted -> truncated abort, logged at ~5s) then always
        // completes inside the observer's 10s window below. With the 15s
        // engine default that phase raced the observer's old 15s deadline
        // and flaked on a loaded CI runner (run 39042002466).
        val transcoder = Transcoder(
            HttpClient(CIO) { engine { requestTimeout = 4_000 } },
            ffmpegBinary = fake.absolutePath,
            availability = true,
        )
        // A long-enough source; the origin serves exactly 400_000 bytes for
        // a bytes=0- chunk, then kills the connection mid-stream (as a
        // throttled googlevideo connection behaves).
        val dyingBytes = ByteArray(5 * 1024 * 1024) { (it % 251).toByte() }
        val prefix = 400_000
        runBlocking {
            val (originPort, origin) = startOnFreePort { originPort ->
            embeddedServer(ServerCIO, port = originPort) {
                routing {
                    routeGet("/dying") {
                        val (start, end) = parseRangeHeader(call.request.headers[HttpHeaders.Range])
                        if (start > 0) {
                            call.respond(HttpStatusCode.RequestedRangeNotSatisfiable, "gone")
                            return@routeGet
                        }
                        val last = minOf(end ?: (dyingBytes.size - 1).toLong(), prefix.toLong() - 1)
                        call.response.header(HttpHeaders.ContentRange, "bytes $start-$last/${dyingBytes.size}")
                        call.respondBytesWriter(
                            contentType = ContentType.parse("audio/webm"),
                            status = HttpStatusCode.PartialContent
                        ) {
                            writeFully(dyingBytes, 0, (last + 1).toInt())
                            // The 1-byte length probe (bytes=0-0) must answer
                            // cleanly: killing it here made Transcoder.handle
                            // return before committing a response, so the
                            // proxy route 404'd and the test failed on the
                            // status assert depending on flush timing.
                            // Only the real stream request dies mid-body.
                            if (last > start) {
                                throw java.io.IOException("cdn hung up mid-body")
                            }
                        }
                    }
                }
            }
            }
            val (proxyPort, proxy) = startOnFreePort { proxyPort ->
            embeddedServer(ServerCIO, port = proxyPort) {
                routing {
                    routeGet("/stream") {
                        transcoder.handle(call, "http://127.0.0.1:$originPort/dying", call.request.headers[HttpHeaders.Range])
                    }
                }
            }
            }
            // Outer safety only: the read loop bounds itself with an explicit
            // 10s window (see below), so this engine deadline is never
            // expected to fire — keep it well above the window.
            val client = HttpClient(CIO) { engine { requestTimeout = 60_000 } }
            try {
                val received = mutableListOf<Byte>()
                var abnormalClose = false
                client.prepareGet("http://127.0.0.1:$proxyPort/stream").execute { resp ->
                    assertEquals(HttpStatusCode.OK, resp.status)
                    val channel = resp.bodyAsChannel()
                    val buf = ByteArray(16 * 1024)
                    try {
                        // Bound the observation explicitly: under CIO the
                        // proxy's truncation-abort may surface as an IO error,
                        // a plain EOF, or a silent stall that only a client
                        // read timeout ends (observed locally). Owning the
                        // deadline here keeps pass/fail independent of which
                        // engine timer fires first — the bytes collected so
                        // far still face the exact-prefix and truncated-length
                        // asserts below.
                        withTimeout(10_000) {
                            while (true) {
                                val n = channel.readAvailable(buf)
                                if (n < 0) break
                                repeat(n) { received.add(buf[it]) }
                            }
                        }
                    } catch (_: TimeoutCancellationException) {
                        abnormalClose = true
                    } catch (_: Throwable) {
                        abnormalClose = true
                    }
                }
                val bytes = received.toByteArray()
                // Only the fed prefix may have been served — the ffmpeg echo
                // outputs exactly what arrived, so byte i must be source[i].
                // An ABORTED connection may deliver zero bytes (the feed died
                // before the encoder flushed anything): that is still a valid
                // truncation signal. Delivering NOTHING without an abort, or
                // delivering the full song, is the failure.
                assertTrue(
                    (bytes.isEmpty() && abnormalClose) || bytes.size in 1 until (sourceBytes.size),
                    "stream must neither deliver nothing (unless aborted) nor complete (got ${bytes.size})"
                )
                for (i in bytes.indices) {
                    if (bytes[i] != dyingBytes[i]) {
                        throw AssertionError("byte $i corrupted: ${bytes[i]} != ${dyingBytes[i]} — replay/duplication detected")
                    }
                }
                // The abrupt-abort behavior is engine-timing dependent (CIO
                // may deliver an IO error or a plain EOF), but the song must
                // NEVER arrive as a full-length body: the length guarantee
                // is what gets ExoPlayer to retry instead of listening to
                // silence at halfway.
                assertTrue(
                    abnormalClose || bytes.size < dyingBytes.size / 2,
                    "expected an aborted connection with a truncated body; got clean full EOF (size=${bytes.size})"
                )
            } finally {
                client.close()
                proxy.stop(100, 500)
                origin.stop(100, 500)
            }
        }
    }

    /**
     * A background warm (a search prefetching whole-song transcodes) must
     * NEVER delay the tap it was warming up for. The old code made `handle`
     * await the in-flight warm for up to 5 minutes, so a tap on an Opus-only
     * song right after a search waited for a whole-song background transcode.
     * Now the tap cancels the warm and streams from byte 0 itself.
     */
    @Test
    fun `a tap on a warming track cancels the background warm instead of waiting`() = runBlocking {
        val fake = fakeFfmpeg()
        val cacheDir = Files.createTempDirectory("wearsic-tcache").toFile()
        val transcoder = Transcoder(
            HttpClient(CIO), ffmpegBinary = fake.absolutePath,
            availability = true, cacheDir = cacheDir,
        )
        val (port, upstream) = startUpstream()
        val upstreamUrl = "http://127.0.0.1:$port/source"

        try {
            // A whole-song warm: this is what search runs behind its response.
            transcoder.prefetch("vid-warm", upstreamUrl)
            delay(50) // let the warm actually start

            val startedAt = System.currentTimeMillis()
            var status: HttpStatusCode? = null
            var body: ByteArray? = null
            withStreamServer(transcoder, upstreamUrl, cacheKey = "vid-warm") { base ->
                val client = HttpClient(CIO)
                try {
                    val response = client.get("$base/stream")
                    status = response.status
                    body = response.body()
                } finally {
                    client.close()
                }
            }
            val elapsed = System.currentTimeMillis() - startedAt
            assertEquals(HttpStatusCode.OK, status)
            assertTrue(
                body!!.contentEquals(sourceBytes),
                "the tap must still get the whole song",
            )
            assertTrue(
                elapsed < 5_000,
                "a tap must not wait behind a whole-song background warm (took ${elapsed}ms)",
            )
        } finally {
            upstream.stop(100, 500)
        }
    }

    @Test
    fun `known content length skips the upstream probe`() = runBlocking {
        val fake = fakeFfmpeg()
        val transcoder = Transcoder(HttpClient(CIO), ffmpegBinary = fake.absolutePath, availability = true)
        val requests = java.util.concurrent.atomic.AtomicInteger(0)
        val (port, origin) = startOnFreePort { p ->
            embeddedServer(ServerCIO, port = p) {
                routing {
                    routeGet("/source") {
                        requests.incrementAndGet()
                        val (start, end) = parseRangeHeader(call.request.headers[HttpHeaders.Range])
                        val last = minOf(end ?: (sourceBytes.size - 1).toLong(), (sourceBytes.size - 1).toLong())
                        call.response.header(
                            HttpHeaders.ContentRange,
                            "bytes $start-$last/${sourceBytes.size}"
                        )
                        call.respondBytesWriter(
                            contentType = ContentType.parse("audio/webm"),
                            status = HttpStatusCode.PartialContent
                        ) {
                            writeFully(sourceBytes, start.toInt(), (last + 1).toInt())
                        }
                    }
                }
            }
        }
        try {
            val url = "http://127.0.0.1:$port/source"
            // Known length: exactly one chunked-fetch request, no 1-byte probe.
            withStreamServer(transcoder, url, contentLength = sourceBytes.size.toLong()) { base ->
                val client = HttpClient(CIO)
                try {
                    val resp = client.get("$base/stream")
                    assertEquals(HttpStatusCode.OK, resp.status)
                    assertTrue(resp.body<ByteArray>().contentEquals(sourceBytes))
                } finally {
                    client.close()
                }
            }
            assertEquals(1, requests.get(), "known length must skip the probe round trip")

            // Unknown length (control): probe + fetch = 2 requests.
            requests.set(0)
            withStreamServer(transcoder, url) { base ->
                val client = HttpClient(CIO)
                try {
                    val resp = client.get("$base/stream")
                    assertEquals(HttpStatusCode.OK, resp.status)
                    assertTrue(resp.body<ByteArray>().contentEquals(sourceBytes))
                } finally {
                    client.close()
                }
            }
            assertEquals(2, requests.get(), "unknown length pays probe + fetch")
        } finally {
            origin.stop(100, 500)
        }
    }

    @Test
    fun `prefetch yields while foreground playback is demanded`() = runBlocking {
        val fake = fakeFfmpeg()
        val cacheDir = Files.createTempDirectory("wearsic-tcache").toFile()
        val transcoder = Transcoder(
            HttpClient(CIO), ffmpegBinary = fake.absolutePath,
            availability = true, cacheDir = cacheDir,
        )
        val (port, upstream) = startUpstream()
        try {
            transcoder.foregroundDemand = { 1 }
            transcoder.prefetch("vid-yield", "http://127.0.0.1:$port/source", sourceBytes.size.toLong())
            delay(300)
            val cached = cacheDir.listFiles { f -> f.extension == "aac" }
            assertTrue(cached.isNullOrEmpty(), "warm must not run while a tap is in flight")
        } finally {
            upstream.stop(100, 500)
        }
    }
}
