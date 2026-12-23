package com.wearsic.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.origin
import io.ktor.server.response.header
import io.ktor.server.response.respond
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

/**
 * Shared-secret auth, peer bucketing, rate-limit helpers, request-error
 * mapping and the account-route gate for the engine. Extracted verbatim
 * from Application.kt (2026-12) so the auth contract can evolve — and be
 * tested — without touching route registration. ApplicationSecurityHelpersTest
 * covers this file's pure helpers.
 */

/**
 * Parses a boolean-ish value. Accepts the common truthy spellings ("1",
 * "true", "yes", case-insensitive, surrounding whitespace). Everything else
 * (null, "0", "false", "no", garbage) is false.
 */
internal fun isTruthy(value: String?): Boolean =
    value?.trim()?.lowercase() in TRUTHY_VALUES

/** [isTruthy] for an environment variable. */
internal fun envTruthy(name: String): Boolean = isTruthy(System.getenv(name))

/**
 * Bind address for main(). An explicit WEARSIC_HOST always wins; otherwise a
 * keyed server (or an explicit unauthenticated-LAN opt-in) listens on every
 * interface, while an open server defaults to loopback so it is not exposed
 * by accident.
 */
internal fun resolveBindHost(
    apiKey: String?,
    explicitHost: String?,
    allowUnauthenticatedLan: Boolean,
): String = explicitHost?.trim()?.takeIf { it.isNotEmpty() }
    ?: if (apiKey != null || allowUnauthenticatedLan) "0.0.0.0" else "127.0.0.1"

/** WEARSIC_REQUIRE_KEY must refuse to boot an open server. */
internal fun shouldRefuseOpenStartup(apiKey: String?, requireKey: Boolean): Boolean =
    apiKey == null && requireKey

private val TRUTHY_VALUES = setOf("1", "true", "yes")

/**
 * RFC 7235: the authentication scheme is case-insensitive, so "bearer X",
 * "BearER X" etc. are all valid. Drops the scheme prefix when present.
 */
private fun String.removePrefixIfBearer(): String {
    val idx = indexOf(' ')
    if (idx < 0) return this
    val scheme = substring(0, idx)
    if (!scheme.equals("Bearer", ignoreCase = true)) return this
    return substring(idx + 1).trim()
}

/** True only when explicitly told this process sits behind a trusted proxy. */
private val trustProxy: Boolean get() = envTruthy("WEARSIC_TRUST_PROXY")

/** Loopback spellings a local reverse proxy/tunnel connects from. */
private fun isLoopbackPeer(host: String): Boolean =
    host == "127.0.0.1" || host == "::1" || host == "localhost" ||
        host == "0:0:0:0:0:0:0:1" || host == "[::1]"

/**
 * Per-client bucket key for rate limiting.
 *
 * The peer half uses the real client address ONLY when both hold:
 *   - the TCP peer is loopback (cloudflared/reverse proxy on this machine),
 *   - WEARSIC_TRUST_PROXY is explicitly enabled.
 * Otherwise the headers are caller-controlled and are ignored, so a remote
 * client can never forge them to mint a fresh bucket per request.
 *
 * CF-Connecting-IP wins when present. For X-Forwarded-For the RIGHTMOST
 * non-empty entry is used: each proxy appends the address it saw, so the last
 * entry was added by our trusted proxy. The leftmost value is entirely
 * client-supplied ("X-Forwarded-For: 1.2.3.4, real-client") and must never
 * key a bucket.
 *
 * Authenticated callers bucket by (peer + key), NOT by key alone: a
 * household sharing one API key previously landed everyone in one bucket, so
 * one heavy user exhausted playback for all of them. The key still separates
 * distinct users on the same device/peer, and the peer separates clients
 * sharing a key.
 */
internal fun ApplicationCall.authPeerKey(): String = peerKeyFrom(
    remoteHost = request.origin.remoteHost ?: "",
    // CF-Connecting-IP is only trustworthy when the request really came
    // through Cloudflare, which always adds CF-Ray. Behind any other proxy a
    // client can send that header itself; without CF-Ray the rightmost
    // X-Forwarded-For entry (appended by the trusted proxy) is used instead.
    cfConnectingIp = request.headers["CF-Connecting-IP"]?.takeIf { request.headers["CF-Ray"] != null },
    forwardedFor = request.headers["X-Forwarded-For"],
    trustProxy = trustProxy,
)

/** Pure, testable half of [ApplicationCall.authPeerKey]. */
internal fun peerKeyFrom(
    remoteHost: String,
    cfConnectingIp: String?,
    forwardedFor: String?,
    trustProxy: Boolean,
): String {
    if (trustProxy && isLoopbackPeer(remoteHost)) {
        cfConnectingIp?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        forwardedFor
            ?.split(',')
            ?.asReversed()
            ?.firstOrNull { it.trim().isNotEmpty() }
            ?.trim()
            ?.let { return it }
    }
    return remoteHost.ifEmpty { "unknown" }
}

/**
 * The API key a request presents: X-Wearsic-Key wins, else an
 * `Authorization: Bearer ...` token. Both are trimmed. Shared by the auth
 * interceptor, [hasValidApiKey] and [clientBucketKey] so authentication and
 * rate-limit bucketing can never disagree about who is authenticated.
 */
internal fun providedApiKey(xWearsicKey: String?, authorization: String?): String? =
    xWearsicKey?.trim()?.takeIf { it.isNotEmpty() }
        ?: authorization
            ?.trim()
            ?.removePrefixIfBearer()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

/** Constant-time shared-secret check against the configured API key. */
internal fun ApplicationCall.hasValidApiKey(apiKey: String): Boolean {
    val provided = providedApiKey(
        request.headers["X-Wearsic-Key"],
        request.headers["Authorization"],
    ) ?: return false
    return MessageDigest.isEqual(
        provided.toByteArray(Charsets.UTF_8),
        apiKey.toByteArray(Charsets.UTF_8),
    )
}

private fun ApplicationCall.clientBucketKey(apiKey: String?): String {
    val provided = providedApiKey(
        request.headers["X-Wearsic-Key"],
        request.headers["Authorization"],
    )
    val authenticated = apiKey != null && provided != null &&
        MessageDigest.isEqual(
            provided.toByteArray(Charsets.UTF_8),
            apiKey.toByteArray(Charsets.UTF_8),
        )
    val peer = authPeerKey()
    return if (authenticated) "$peer|$provided" else peer
}

/** Acquires a rate-limit permit or responds 429 + Retry-After and returns false. */
internal suspend fun ApplicationCall.checkRateLimited(
    limiter: RateLimiter,
    apiKey: String?,
    message: String,
): Boolean {
    val key = clientBucketKey(apiKey)
    if (limiter.tryAcquire(key)) return true
    response.header("Retry-After", limiter.retryAfterSeconds(key).toString())
    respond(HttpStatusCode.TooManyRequests, ErrorResponse(message))
    return false
}

/**
 * Runs a blocking SQLite call off Ktor's call-group threads. The Database
 * uses a single shared connection + lock, and a WAL checkpoint on slow phone
 * storage can stall every other DB-touching request if one runs on a call
 * thread. All route DB access goes through this.
 */
internal suspend fun <T> dbCall(block: () -> T): T = withContext(Dispatchers.IO) { block() }

/** Maps request-parsing failures to the (400, message) pair. */
internal fun mapRequestError(cause: Throwable?): Pair<HttpStatusCode, String> = when (cause) {
    null -> HttpStatusCode.BadRequest to "Invalid request"
    is SerializationException -> HttpStatusCode.BadRequest to "Malformed JSON body"
    is BadRequestException -> HttpStatusCode.BadRequest to "Invalid request"
    is IllegalArgumentException -> HttpStatusCode.BadRequest to "Invalid request"
    else -> HttpStatusCode.BadRequest to "Invalid request"
}

/**
 * SSRF allowlist for /api/playlist?url=. Only YouTube origins may be
 * resolved: youtu.be, youtube.com, music.youtube.com and their www/nocookie
 * variants. Case-insensitive host match; userinfo/ports do not smuggle
 * another host past java.net.URI parsing.
 */
internal val YOUTUBE_HOSTS = setOf(
    "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com",
    "youtu.be", "www.youtu.be", "youtube-nocookie.com", "www.youtube-nocookie.com"
)

internal fun isYouTubeUrl(raw: String): Boolean {
    val host = try {
        java.net.URI(raw.trim()).host?.lowercase()
    } catch (_: Exception) {
        null
    } ?: return false
    return host in YOUTUBE_HOSTS || YOUTUBE_HOSTS.any { host.endsWith(".$it") }
}

/** Special playlist id served from the YouTube Music account. */
internal const val ACCOUNT_LIKED_PLAYLIST_ID = "account:liked"

/** Playlist ref prefix for a YouTube mix/radio: account-mix:<browseId>. */
internal const val ACCOUNT_MIX_PREFIX = "account-mix:"

/** Playlist ref prefix for an account playlist: account-playlist:<browseId>. */
internal const val ACCOUNT_PLAYLIST_PREFIX = "account-playlist:"

/** Playlist ref prefix for an album page: account-album:<browseId>. */
internal const val ACCOUNT_ALBUM_PREFIX = "account-album:"

/**
 * Account routes are ALWAYS key-gated, even on an open server: the YouTube
 * cookie is a full account credential (same policy as the cookie config
 * routes). Responds 403 and returns false when no API key is configured.
 */
internal suspend fun io.ktor.server.application.ApplicationCall.requireAccountKey(apiKey: String?): Boolean {
    if (apiKey != null) return true
    respond(
        io.ktor.http.HttpStatusCode.Forbidden,
        ErrorResponse(
            "YouTube account configuration requires WEARSIC_API_KEY to be set — " +
                "refusing open-mode access"
        )
    )
    return false
}
