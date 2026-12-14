package com.wearsic.app.network

import java.io.IOException
import okhttp3.Request
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The LAN-only cleartext guard runs before the auth interceptor: a public
 * http:// URL is refused locally, so the API key is never attached to (or
 * sent over) a cleartext internet request.
 */
class WearsicHttpCleartextTest {

    @Test
    fun `public cleartext request is rejected before connecting`() {
        val request = Request.Builder().url("http://example.com/api/search").build()
        val error = assertThrows(IOException::class.java) {
            WearsicHttp.client.newCall(request).execute()
        }
        assertTrue(
            "the refusal must explain the https requirement: ${error.message}",
            error.message.orEmpty().contains("https"),
        )
    }

    @Test
    fun `lan cleartext passes the guard`() {
        // Port 1 refuses immediately: reaching a connect error (instead of
        // the policy refusal) proves the guard let the LAN address through.
        val request = Request.Builder().url("http://127.0.0.1:1/api").build()
        val error = assertThrows(IOException::class.java) {
            WearsicHttp.client.newCall(request).execute()
        }
        assertFalse(
            "a LAN address must not be refused by the cleartext guard: ${error.message}",
            error.message.orEmpty().contains("Refusing cleartext"),
        )
    }

    @Test
    fun `image client refuses public cleartext too`() {
        val request = Request.Builder().url("http://example.com/art.jpg").build()
        val error = assertThrows(IOException::class.java) {
            WearsicHttp.imageClient.newCall(request).execute()
        }
        assertTrue(error.message.orEmpty().contains("https"))
    }

    @Test
    fun `image client never sends the api key while the api client does`() {
        val seenKeys = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            seenKeys.add(exchange.requestHeaders.getFirst("X-Wearsic-Key"))
            val body = "ok".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/art.jpg"
            WearsicHttp.setApiKey("test-key-for-image-client")
            try {
                WearsicHttp.imageClient.newCall(Request.Builder().url(url).build()).execute().use { }
                assertTrue("image request reached the test server", seenKeys.isNotEmpty())
                assertTrue(
                    "X-Wearsic-Key must never reach a third-party image host",
                    seenKeys.last() == null,
                )
                WearsicHttp.client.newCall(Request.Builder().url(url).build()).execute().use { }
                assertTrue(
                    "the API client must still authenticate to the server",
                    seenKeys.last() == "test-key-for-image-client",
                )
            } finally {
                WearsicHttp.setApiKey("")
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `stale public stream url is rewritten to the configured server`() {
        // Saved queues persist stream URLs baked in at fetch time. A queue
        // saved against a public-IP profile keeps that host after the user
        // is back on a LAN server, and playback died on the cleartext guard
        // ("Refusing cleartext http:// to <public-ip>") even though the
        // configured server was a LAN address. Requests under /api/stream/
        // must be re-pointed at the configured server (key attached there).
        val seenPaths = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val seenKeys = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            seenPaths.add(exchange.requestURI.path)
            seenKeys.add(exchange.requestHeaders.getFirst("X-Wearsic-Key"))
            val body = "ok".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            WearsicHttp.setServerBaseUrl("http://127.0.0.1:${server.address.port}")
            WearsicHttp.setApiKey("test-key-for-stream-rewrite")
            try {
                val stale = Request.Builder()
                    .url("http://61.2.254.214:8080/api/stream/dQw4w9WgXcQ")
                    .build()
                WearsicHttp.client.newCall(stale).execute().use { response ->
                    assertTrue("rewritten stream request succeeds", response.isSuccessful)
                }
                assertTrue(
                    "request was re-pointed at the configured server: $seenPaths",
                    seenPaths.last() == "/api/stream/dQw4w9WgXcQ",
                )
                assertTrue(
                    "the rewritten server request keeps its API key",
                    seenKeys.last() == "test-key-for-stream-rewrite",
                )
            } finally {
                WearsicHttp.setApiKey("")
                WearsicHttp.setServerBaseUrl("")
            }
        } finally {
            server.stop(0)
        }
    }
}
