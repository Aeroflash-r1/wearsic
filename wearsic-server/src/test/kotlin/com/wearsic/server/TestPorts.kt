package com.wearsic.server

import java.net.InetAddress
import java.net.ServerSocket

/**
 * Picks a currently-free loopback TCP port for tests that used to bind
 * Ktor with `port = 0` and read the bound port back via
 * `resolvedConnectors()` — an API Ktor 3 removed (the CIO engine no
 * longer exposes its bound sockets). The port is released before the
 * test server binds it, so a racing process could theoretically win it;
 * on a test runner that window is negligible, and a lost race fails the
 * test loudly at bind time instead of silently testing the wrong server.
 */
internal fun freeLoopbackPort(): Int =
    ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { it.localPort }

/**
 * Waits until [port] accepts a TCP connection. Ktor 3's
 * `start(wait = false)` returns before the connector is bound (in Ktor 2
 * the now-removed `resolvedConnectors()` suspend call doubled as the
 * readiness wait), so tests must poll before dialing — otherwise the
 * first client request races the bind and reads as a truncated stream.
 * The probe connection is closed without sending HTTP, so request
 * counters in route handlers are unaffected.
 */
internal fun awaitLoopbackPort(port: Int, timeoutMs: Long = 10_000) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        try {
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 250)
            }
            return
        } catch (_: Exception) {
            Thread.sleep(25)
        }
    }
    throw AssertionError("test server did not listen on port $port within ${timeoutMs}ms")
}
