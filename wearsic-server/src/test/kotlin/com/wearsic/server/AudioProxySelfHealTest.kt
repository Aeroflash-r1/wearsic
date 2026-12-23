package com.wearsic.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins the dead-URL contract for LEAN targets (a resolved target that already
 * carries `contentLength`, so `proxyTarget` skips the up-front 1-byte probe):
 *
 *  - a dead URL must surface as `ProxyOutcome.UpstreamError` (here: a 502 to
 *    the client), NOT as an aborted response that was already committed —
 *    otherwise `handle()` never reaches its self-heal retry;
 *  - a 403 on an OPEN-ended range (`bytes=N-`) is not proof of a dead URL
 *    (throttled networks answer open ranges with 403 while closed ranges
 *    work), so the proxy must still fall back to closed-range chunks and
 *    deliver the whole body.
 */
class AudioProxySelfHealTest {

    private val payload = ByteArray(128 * 1024) { i -> ((i * 13 + 7) and 0xFF).toByte() }

    private fun withOrigin(
        contentLength: Long,
        handler: suspend RoutingContext.() -> Unit,
        block: suspend ApplicationTestBuilder.() -> Unit,
    ) {
        OpenRangeCapability.clear()
        val port = freeLoopbackPort()
        val server = embeddedServer(ServerCIO, port = port, host = "127.0.0.1") {
            routing {
                get("/audio") { handler() }
            }
        }.start(wait = false)
        awaitLoopbackPort(port)
        try {
            val origin = "http://127.0.0.1:$port"
            testApplication {
                val gateway = FakeYoutubeMetadataClient().apply {
                    streamTargets["vid"] = StreamTarget(
                        url = "$origin/audio",
                        mimeType = "audio/mp4",
                        contentLength = contentLength,
                    )
                }
                val dbFile = Files.createTempFile("wearsic-selfheal", ".db").toFile().apply { deleteOnExit() }
                val client = HttpClient(CIO)
                val transcoder = Transcoder(client, availability = false)
                val audioProxy = AudioProxy(
                    gateway, client, transcoder,
                    upstreamGuard = UpstreamUrlGuard(allowPrivateForTests = true),
                )
                val orchestrator = MetadataSearchOrchestrator(
                    metadata = object : MetadataSource {
                        override suspend fun searchSongs(query: String, limit: Int) = emptyList<YtmTrack>()
                        override fun toTrackDto(track: YtmTrack) = TrackDto(track.videoId, "t", "u")
                    },
                    youtube = gateway,
                )
                application {
                    module(gateway, Database(dbFile.absolutePath), audioProxy, null, orchestrator, transcoder)
                }
                block()
            }
        } finally {
            OpenRangeCapability.clear()
            server.stop(200, 1_000)
        }
    }

    @Test
    fun `lean target with a dead URL answers 502 instead of an aborted committed stream`() {
        withOrigin(
            contentLength = payload.size.toLong(),
            handler = { call.respond(HttpStatusCode.Forbidden, "dead url") },
        ) {
            val resp = client.get("/api/stream/vid")
            assertEquals(
                HttpStatusCode.BadGateway, resp.status,
                "a dead lean-target URL must fail cleanly so the proxy can retry",
            )
            val body = resp.bodyAsText()
            assertTrue(body.contains("HTTP 403"), "expected the upstream 403 to surface, got: $body")
        }
    }

    @Test
    fun `open-range 403 on a lean target falls back to closed chunks and delivers the song`() {
        withOrigin(
            contentLength = payload.size.toLong(),
            handler = {
                val range = call.request.headers[HttpHeaders.Range].orEmpty()
                if (Regex("^bytes=\\d+-$").matches(range)) {
                    // Throttled-network shape: open-ended ranges are refused.
                    call.respond(HttpStatusCode.Forbidden, "open ranges refused")
                } else {
                    val (start, end) = parseRangeHeader(range)
                    val last = minOf(end ?: (payload.size - 1).toLong(), (payload.size - 1).toLong())
                    call.response.header(HttpHeaders.ContentRange, "bytes $start-$last/${payload.size}")
                    call.respondBytesWriter(
                        contentType = ContentType.parse("audio/mp4"),
                        status = HttpStatusCode.PartialContent,
                    ) {
                        var off = start.toInt()
                        val stop = (last + 1).toInt()
                        while (off < stop) {
                            val n = minOf(32 * 1024, stop - off)
                            writeFully(payload, off, off + n)
                            off += n
                        }
                    }
                }
            },
        ) {
            val channel = client.get("/api/stream/vid").bodyAsChannel()
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = channel.readAvailable(buf)
                if (n < 0) break
                if (n == 0) channel.awaitContent() else out.write(buf, 0, n)
            }
            val received = out.toByteArray()
            assertEquals(payload.size, received.size, "proxy truncated the stream")
            assertTrue(payload.contentEquals(received), "proxy corrupted the stream")
        }
    }
}
