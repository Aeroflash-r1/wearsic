@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.wearsic.server

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber

/**
 * Matches API_CONTRACT.md exactly. The client parses these defensively with
 * kotlinx.serialization (unknown keys ignored, missing fields defaulted), so
 * new fields can be added freely later, but `videoId` must never be renamed
 * or removed within this client generation.
 *
 * PROTOBUF FIELD NUMBERS ARE A WIRE CONTRACT: the big list endpoints
 * (search / related / album search / playlist tracks / recommendations /
 * mood / ai playlist) can be answered as `application/x-protobuf` when the
 * client sends that in Accept (see Application.respondNegotiated). The
 * @ProtoNumber values below must match the watch's mirror DTOs in
 * WearsicNetworkModels.kt exactly and must NEVER be renumbered or reused —
 * deprecate a field, don't move it. JSON encoding ignores these annotations.
 */
@Serializable
data class TrackDto(
    @ProtoNumber(1) val videoId: String,
    @ProtoNumber(2) val title: String,
    @ProtoNumber(3) val uploader: String,
    @ProtoNumber(4) val durationMs: Long = 0L,
    @ProtoNumber(5) val thumbnailUrl: String? = null,
    /**
     * Album name when the source knows it (YouTube Music search rows carry it;
     * related/radio/playlist rows usually do not). This is what lets the
     * watch's player disc resolve "open the album for this song" without
     * guessing from the title alone.
     */
    @ProtoNumber(6) val albumName: String? = null,
    /**
     * Raw upload-age text from the related rail ("17y ago", "3 months ago").
     * Not parsed into a date — YouTube serves human text, not timestamps —
     * so the recommendation engine translates it into a recency boost.
     * Null on sources that do not carry it (search rows, extractor path).
     */
    @ProtoNumber(7) val uploadAgeText: String? = null,
    // Field 8 is RESERVED for the watch's legacy `album` alias (its TrackDto
    // carries both `album` and `albumName`; this server only ever sends
    // albumName). The next server-side TrackDto field must be number 9.
    /**
     * The `UC…` channel id the source row's artist links to, when known
     * (search/playlist rows). Lets the watch open the artist page directly
     * by channel id — no name-resolution search round trip on the server.
     * Null on sources that do not carry the link (extractor rows).
     */
    @ProtoNumber(9) val artistChannelId: String? = null,
)

@Serializable
data class SearchResponse(@ProtoNumber(1) val results: List<TrackDto>)

/** `/api/albums/resolve`: the album for a video, or null when unknown. */
@Serializable
data class AlbumResolveResponse(val album: AlbumDto? = null)

@Serializable
data class SuggestionsResponse(val suggestions: List<String>)

@Serializable
data class RelatedResponse(@ProtoNumber(1) val results: List<TrackDto>)

@Serializable
data class AlbumDto(
    @ProtoNumber(1) val id: String, // full playlist URL, not a bare id — per contract
    @ProtoNumber(2) val name: String,
    @ProtoNumber(3) val uploader: String,
    @ProtoNumber(4) val thumbnailUrl: String? = null,
    /** Number of tracks in the album (0 = unknown) — real albums have many,
     * auto-generated single "albums" have exactly 1. Used to rank
     * same-named album search results so a real LP beats publisher junk. */
    @ProtoNumber(5) val trackCount: Long = 0,
    /** Whether YT Music marks the album's channel as verified/artist-owned. */
    @ProtoNumber(6) val uploaderVerified: Boolean = false,
)

/**
 * Protobuf-branch shape of GET /api/search/albums. The JSON contract is a
 * bare `AlbumDto` array and stays that way; a bare list has no Protobuf
 * message root, so the binary branch wraps it. Never sent as JSON.
 */
@Serializable
data class AlbumSearchResponse(@ProtoNumber(1) val results: List<AlbumDto>)

@Serializable
data class PlaylistTracksResponse(
    @ProtoNumber(1) val id: String,
    @ProtoNumber(2) val name: String,
    @ProtoNumber(3) val tracks: List<TrackDto>,
)

@Serializable
data class PlaylistSummaryDto(
    val id: String,
    val name: String,
    val trackCount: Int,
    val thumbnailUrl: String? = null,
)

@Serializable
data class CreatePlaylistRequest(val name: String)

@Serializable
data class RenamePlaylistRequest(val name: String)

@Serializable
data class ExtractionHealthDto(
    val successCount: Int = 0,
    val failureCount: Int = 0,
    val failureRatePercent: Int = 0,
    val consecutiveFailures: Int = 0,
    val lastError: String? = null,
    // Failure-classification context: WHEN each outcome last happened, so
    // "YouTube broke the engine" (recent failures, long-run successes) can be
    // told apart from "never extracted anything" and from transient outages.
    val lastSuccessAtMillis: Long = 0,
    val lastFailureAtMillis: Long = 0,
)

@Serializable
data class UpdateStatusDto(
    // "idle" | "checking" | "staged" — "staged" means a new engine is
    // downloaded and waiting for the supervisor to apply on restart.
    val status: String = "idle",
    val latestKnownVersion: String? = null,
    val lastCheckAtMillis: Long = 0,
    val lastError: String? = null,
    val stagedVersion: String? = null,
    // Update/rollback loop visibility: how many times the current target has
    // been staged, and why the supervisor last rolled back (if it ever did).
    val updateAttempt: Int = 0,
    val rollbackReason: String? = null,
    // Preview of the target release's GitHub notes (first ~400 chars,
    // newline-joined). Optional + nullable everywhere so a rollback with no
    // notes, an old staged state file, or an old client all stay compatible.
    val latestNotes: String? = null,
)

/**
 * /diag — public, secret-free performance surface. The percentiles are the
 * same ones embedded in /health; the counters are what make them actionable.
 */
@Serializable
data class DiagResponse(
    val latency: Map<String, LatencyStatsDto> = emptyMap(),
    val upstreamRangeRefusals: Int = 0,
    val upstreamOpenRangeRefusals: Int = 0,
    /**
     * Site-local IPv4 of this device, enumerated by the JVM. Shell-side
     * probes (iproute2/ifconfig/fib_trie) are routinely blinded by Modern
     * Android app restrictions, so the CLI/installer ask the running
     * engine as their last-resort LAN detection probe.
     */
    val lanAddress: String? = null,
)

/**
 * Readiness ("can Wearsic currently serve music right now?") — the deeper
 * counterpart to /health ("is the process alive?"). Deliberately cheap:
 * no network, no extraction, no secrets.
 */
@Serializable
data class ReadyResponse(
    val ready: Boolean,
    val database: Boolean,
    val extractor: Boolean,
    val transcoder: Boolean,
    val engineVersion: String = ServerVersion.VERSION,
)

/**
 * `GET /setup/status` — booleans only (which wizard steps are done), safe
 * to answer without the API key like /ready's liveness form. Never
 * carries the key or cookie values.
 */
@Serializable
data class SetupStatusResponse(
    val version: String = ServerVersion.VERSION,
    val apiKeyConfigured: Boolean = false,
    val cookieConfigured: Boolean = false,
    val transcoderAvailable: Boolean = false,
)

@Serializable
data class HealthResponse(
    val status: String = "ok",
    // ServerVersion.VERSION is the single source of truth (build.gradle.kts
    // parses it so the JAR name and /health always agree).
    val version: String = ServerVersion.VERSION,
    val serverName: String = "Wearsic Engine",
    // True when ffmpeg was found, so server-side AAC conversion works for
    // songs YouTube only offers in Opus/WebM. Purely informational — the app
    // parses health leniently and ignores unknown fields.
    val transcoderAvailable: Boolean = false,
    // Self-healing observability: is the extraction engine succeeding, is the
    // canary (probe of a permanent video) passing, and is an engine update
    // staged? Optional + nullable so old monitoring scripts stay compatible.
    val extraction: ExtractionHealthDto? = null,
    val canaryHealthy: Boolean? = null,
    val update: UpdateStatusDto? = null,
    // Crash visibility: how many uncaught throwables were captured since
    // install (files in state/crashes) and when the newest happened. Zero
    // means "none recorded", not "none happened before capture existed".
    val crashCount: Int = 0,
    val lastCrashAtMillis: Long = 0,
    // Throttle visibility: CDN range refusals since boot (see UpstreamStats).
    // High counts with failing streams = throttled network (cookie/wait),
    // not a broken engine (update).
    val upstreamRefusals: Int = 0,
    // Hot-path latency percentiles over the last ~256 samples per metric
    // (see LatencyMetrics). Counts only, no user data, no secrets: this is what
    // turns "it feels slow" into "extract p90 = 9.8s, lean p90 = 0.4s".
    val latency: Map<String, LatencyStatsDto>? = null,
    // Process uptime in milliseconds (when the JVM was started). Optional and
    // nullable so older clients parse this defensively; the web dashboard and
    // the watch's Engine Dashboard use it for "uptime".
    val uptimeMs: Long? = 0L,
)

/**
 * /api/prewarm result. `ready = true` means the stream target is resolved and
 * cached, so the playback request that follows can start without waiting for
 * extraction. No audio bytes cross the wire.
 */
@Serializable
data class PrewarmResponse(val ready: Boolean)

@Serializable
data class ErrorResponse(val error: String)

/**
 * Unauthenticated liveness answer from /health when an API key is configured
 * but the request carries no valid one. Deliberately minimal: extraction
 * errors, update state, crash counts, transcoder/canary details and latency
 * stay behind the key.
 */
@Serializable
data class LivenessResponse(val status: String = "ok")

/** Unauthenticated /ready answer: readiness only, no component breakdown. */
@Serializable
data class ReadyLivenessResponse(val ready: Boolean)


@Serializable
data class YoutubeCookieRequest(val cookie: String)

@Serializable
data class YoutubeCookieStatus(val hasCookie: Boolean)

/** Cookie paste from the /setup page (bare cookie or a full header block). */
@Serializable
data class AccountCookieRequest(val cookie: String)

/** One titled shelf of the signed-in home feed. */
@Serializable
data class AccountShelfDto(val title: String, val tracks: List<TrackDto> = emptyList())

/** POST /api/account/rate: LIKE / DISLIKE / INDIFFERENT for a song. */
@Serializable
data class AccountRateRequest(val videoId: String, val rating: String = "LIKE")

@Serializable
data class AccountRateResponse(val videoId: String, val rating: String, val ok: Boolean)

/** One playlist from the account's YouTube Music library. */
@Serializable
data class AccountPlaylistDto(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val thumbnailUrl: String? = null,
)

/**
 * POST /api/account/playlist/edit: add or remove songs on a playlist.
 * `playlistId` accepts a raw YouTube playlist id (or `VL…` browse id) or
 * the app's `account:liked` reference (edits the like feed).
 */
@Serializable
data class AccountPlaylistEditRequest(
    val playlistId: String,
    val action: String = "add",
    val videoIds: List<String> = emptyList(),
)

@Serializable
data class AccountPlaylistEditResponse(
    val playlistId: String,
    val action: String,
    val videoIds: List<String>,
    val ok: Boolean,
)

/** One artist from the account's YouTube Music library. */
@Serializable
data class AccountArtistDto(
    val id: String,
    val name: String,
    val subtitle: String? = null,
    val thumbnailUrl: String? = null,
)

/** GET /api/account/artist: the artist's real catalog with their portrait. */
@Serializable
data class AccountArtistDetailDto(
    val id: String,
    val name: String,
    val subtitle: String? = null,
    val thumbnailUrl: String? = null,
    val tracks: List<TrackDto> = emptyList(),
    val albums: List<YouTubeAccountService.AccountMix> = emptyList(),
)

/** POST /api/account/library: save/remove a song, album, playlist or artist. */
@Serializable
data class AccountLibraryRequest(
    val action: String = "add",
    val type: String = "song",
    val id: String,
)

@Serializable
data class AccountLibraryResponse(val action: String, val type: String, val id: String, val ok: Boolean)

@Serializable
data class RecommendationsRequest(
    val seedTrackIds: List<String> = emptyList(),
    val topArtists: List<String> = emptyList(),
    val excludeTrackIds: List<String> = emptyList(),
    val limit: Int = 0,
    // Incremented by the watch on each manual refresh, so the server serves a
    // freshly rotated candidate pool instead of the same cached 25 forever.
    val refreshNonce: Int = 0,
    // Genre taste hints ("chill", "workout", …) derived from the user's
    // listening; narrows the candidate pool toward those vibes.
    val genres: List<String> = emptyList(),
)

@Serializable
data class RecommendationsResponse(@ProtoNumber(1) val results: List<TrackDto>)

@Serializable
data class AiPlaylistRequest(
    val name: String,
    val genres: List<String> = emptyList(),
    val seedTrackIds: List<String> = emptyList(),
    val topArtists: List<String> = emptyList(),
    val limit: Int = 15,
)

@Serializable
data class AiPlaylistResponse(
    @ProtoNumber(1) val name: String,
    @ProtoNumber(2) val tracks: List<TrackDto> = emptyList(),
    @ProtoNumber(3) val aiUsed: Boolean = false,
)

/** `POST /api/mood` — a real mood mix, personalized from listening seeds. */
@Serializable
data class MoodRequest(
    /** Canonical mood id ("chill", "pop", "workout", ...). */
    val mood: String,
    /** Recent/current listening seeds (up to 6) used for taste bias. */
    val seedTrackIds: List<String> = emptyList(),
    /** ids to never repeat (current queue + recently played). */
    val excludeTrackIds: List<String> = emptyList(),
)

@Serializable
data class MoodResponse(
    @ProtoNumber(1) val mood: String,
    @ProtoNumber(2) val results: List<TrackDto>,
)

/**
 * `/api/app/version` — the latest Wear OS APK this server can offer.
 *
 * `available` is about the ARTIFACT, not freshness: the watch compares
 * [versionName] (and [versionCode] when non-zero) with its own build. A
 * server that has not cached an APK yet (and cannot reach GitHub) answers
 * with `available=false` plus a short [error], which the watch renders as a
 * non-fatal "update check failed" row.
 */
@Serializable
data class AppUpdateResponse(
    val available: Boolean = false,
    val versionName: String? = null,
    val versionCode: Int = 0,
    val sizeBytes: Long = 0,
    /** Lowercase SHA-256 of the exact APK `/api/app/download` serves. */
    val sha256: String? = null,
    /** Release notes preview (plain text, already clamped server-side). */
    val notes: String? = null,
    val error: String? = null,
)

/**
 * One component of the unified update manifest (`GET /api/updates/manifest`).
 * `downloadPath` is server-relative and always goes through the same /api key
 * check as the manifest itself.
 */
@Serializable
data class UpdateArtifactDto(
    val available: Boolean = false,
    val versionName: String? = null,
    val versionCode: Int = 0,
    val sizeBytes: Long = 0,
    val sha256: String? = null,
    val notes: String? = null,
    val downloadPath: String? = null,
    val error: String? = null,
)

/**
 * Unified update view for the phone's Update Center: what the server can
 * offer for itself, the watch and the phone in one round trip. Artifacts are
 * still verified individually (SHA-256 + Android's APK signature check).
 */
@Serializable
data class UpdateManifestResponse(
    val schema: Int = 1,
    val serverVersion: String,
    val generatedAtMillis: Long,
    val watch: UpdateArtifactDto = UpdateArtifactDto(),
    val phone: UpdateArtifactDto = UpdateArtifactDto(),
)

/**
 * Tunnel state advertised to the phone's remote-access card
 * (`GET /api/tunnel`), read from the `wearsic cloudflare` CLI's
 * `<state>/cloudflare.json`. `url` is the permanent Worker address when a
 * Worker is deployed; `origin` is the current Quick Tunnel address (random,
 * changes on restart). Null fields mean no tunnel has been recorded yet.
 */
@Serializable
data class TunnelStatusResponse(
    val url: String? = null,
    val origin: String? = null,
    val worker: String? = null,
    val status: String? = null,
    val updatedAtMillis: Long = 0L,
)

/**
 * Cache-admin surface (`GET /api/cache/status`, `POST /api/cache/clear`).
 * Sizes and removal counts only — never keys or values. JSON-only: these
 * admin endpoints are not Protobuf-negotiated, so no field numbers.
 */
@Serializable
data class CacheStatDto(
    val size: Int = 0,
    val maxSize: Int = 0,
)

@Serializable
data class CacheStatusResponse(
    val caches: Map<String, CacheStatDto> = emptyMap(),
)

/**
 * Result of POST /api/admin/engine/update (phone "Fix server"):
 * whether a newer signed engine exists, whether it was staged for the
 * supervisor to apply, and the failure text when it was not.
 */
@Serializable
data class EngineUpdateResponse(
    val available: Boolean = false,
    val version: String? = null,
    val staged: Boolean = false,
    val notes: String? = null,
    val latestKnownVersion: String? = null,
    val error: String? = null,
)

@Serializable
data class CacheClearResponse(
    val cleared: Map<String, Int> = emptyMap(),
    val total: Int = 0,
)
