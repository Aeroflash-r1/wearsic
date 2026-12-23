package com.wearsic.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.json.Json
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest
import io.ktor.server.routing.Route
import io.ktor.server.routing.intercept

/** Token inside the dashboard HTML that the live boot JSON replaces. */
private const val DASHBOARD_BOOT_TOKEN = "\"__WEARSIC_BOOT__\""

/** Size of the deterministic front-door Range probe body (64 KiB). */
private const val FRONT_DOOR_PROBE_BYTES = 64 * 1024

private val PROBE_RANGE_REGEX = Regex("^bytes=(\\d+)-(\\d*)$")

/**
 * Strict single-range parser for the front-door probe (`bytes=N-M`).
 * Returns null for anything unsupported; the caller distinguishes "no Range
 * header" (200 + full body) from "bad Range" (416).
 */
private fun parseProbeRange(header: String?, size: Int): Pair<Int, Int>? {
    if (header.isNullOrBlank()) return null
    val m = PROBE_RANGE_REGEX.find(header.trim()) ?: return null
    val start = m.groupValues[1].toLongOrNull()?.takeIf { it < size }?.toInt() ?: return null
    val rawEnd = m.groupValues[2]
    val end = if (rawEnd.isEmpty()) {
        size - 1
    } else {
        rawEnd.toLongOrNull()?.coerceAtMost(size - 1L)?.toInt() ?: return null
    }
    if (end < start) return null
    return start to end
}

/**
 * The engine status dashboard, served at `/` (also what a browser that
 * lands on the engine's address sees). Read once from the jar and cached
 * for the process lifetime — [DASHBOARD_BOOT_TOKEN] inside it is replaced
 * per request by the current health/diag snapshot, so a browser paints
 * real data on FIRST open (and then self-refreshes over /health + /diag).
 */
private val dashboardHtml: ByteArray by lazy {
    val stream = object {}.javaClass.classLoader?.getResourceAsStream("web/index.html")
        ?: Thread.currentThread().contextClassLoader?.getResourceAsStream("web/index.html")
    if (stream == null) {
        bootLog.error(
            "web/index.html is missing from the engine jar — the status dashboard " +
                "at '/' is unavailable (rebuild wearsic-server)."
        )
        ByteArray(0)
    } else {
        stream.use { it.readBytes() }
    }
}

/** JSON serializer for the dashboard boot payload (stable field set). */
private val dashboardJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }

/**
 * Account setup page, served at `/setup`. The page itself is static HTML
 * (no secret embedded); every API call it makes requires the server's API
 * key, which the user types (or passes as ?key=, printed by `wearsic setup`).
 */
private val setupHtml: ByteArray by lazy {
    val stream = object {}.javaClass.classLoader?.getResourceAsStream("web/setup.html")
        ?: Thread.currentThread().contextClassLoader?.getResourceAsStream("web/setup.html")
    if (stream == null) {
        bootLog.error("web/setup.html is missing from the engine jar")
        ByteArray(0)
    } else {
        stream.use { it.readBytes() }
    }
}

/**
 * Builds the boot payload embedded into the dashboard: the CURRENT
 * health + diag snapshot (so first paint is real data) plus the server
 * wall clock (so the page's own "checked Ns ago" ages are correct even
 * before the first refresh). `<` is escaped in the JSON so no
 * `</script` sequence inside a server-supplied string can break out of
 * the inline script that receives it.
 */
private fun dashboardBootJson(health: HealthResponse, diag: DiagResponse): String {
    fun safe(raw: String): String = raw.replace("<", "\\u003c")
    val healthJson = safe(dashboardJson.encodeToString(HealthResponse.serializer(), health))
    val diagJson = safe(dashboardJson.encodeToString(DiagResponse.serializer(), diag))
    return """{"health":$healthJson,"diag":$diagJson,"nowMillis":${System.currentTimeMillis()}}"""
}

internal fun Route.publicHealthRoutes(ctx: RouteContext) {
    val apiKey = ctx.apiKey
    val database = ctx.database
    val transcoder = ctx.transcoder
    val healthMeter = ctx.healthMeter
    val canary = ctx.canary
    val engineUpdater = ctx.engineUpdater
    val crashReporter = ctx.crashReporter
    val dashboardEnabled = ctx.dashboardEnabled

    /**
     * One shared snapshot builder for everything that needs the engine
     * self-report: /health (the watch + CLI), and the `/` dashboard
     * (browsers). Before this, only /health assembled it; adding the
     * dashboard would have duplicated every field wiring — and for sure
     * they would have drifted apart.
     */
    fun buildHealthResponse(): HealthResponse {            val extraction = healthMeter?.let {
            ExtractionHealthDto(
                successCount = it.successCount,
                failureCount = it.failureCount,
                failureRatePercent = it.failureRatePercent(),
                consecutiveFailures = it.consecutiveFailures(),
                lastError = it.lastError,
                lastSuccessAtMillis = it.lastSuccessAtMillis,
                lastFailureAtMillis = it.lastFailureAtMillis,
            )
        }
        val update = engineUpdater?.let {
            val snap = it.updateSnapshot()
            UpdateStatusDto(
                status = if (snap.staged) "staged" else "idle",
                latestKnownVersion = it.latestKnownVersion,
                lastCheckAtMillis = it.lastCheckAtMillis,
                lastError = it.lastCheckError,
                stagedVersion = snap.stagedVersion,
                updateAttempt = snap.attemptCount,
                rollbackReason = snap.rollbackReason,
                latestNotes = snap.latestNotes,
            )
        }
        return HealthResponse(
            transcoderAvailable = transcoder.available,
            extraction = extraction,
            canaryHealthy = canary?.lastProbeHealthy,
            update = update,
            crashCount = crashReporter?.crashCount() ?: 0,
            lastCrashAtMillis = crashReporter?.lastCrash()?.atMillis ?: 0,
            upstreamRefusals = UpstreamStats.rangeRefusals.get(),
            latency = LatencyMetrics.snapshot(),
            uptimeMs = (System.nanoTime() - processStartedAtNanos) / 1_000_000L,
        )
    }

    /** /diag snapshot — the percentile + throttle-counters payload. */
    fun diagSnapshot(): DiagResponse = DiagResponse(
        latency = LatencyMetrics.snapshot(),
        upstreamRangeRefusals = UpstreamStats.rangeRefusals.get(),
        upstreamOpenRangeRefusals = UpstreamStats.openRangeRefusals.get(),
        lanAddress = lanAddress(),
    )

    // /health = LIVENESS ("is the process alive?"). Public, cheap,
    // secret-free. /ready answers "can it serve music right now?".
    // When a key IS configured, an unauthenticated caller only gets the
    // minimal liveness answer: extraction errors, update state, crash
    // counts and the transcoder/canary details are diagnostics, not
    // liveness, and belong behind the key like /diag.
    get("/health") {
        if (apiKey != null && !call.hasValidApiKey(apiKey)) {
            call.respond(LivenessResponse())
            return@get
        }
        call.respond(buildHealthResponse())
    }

    // The flagship status page: open the engine's address in any
    // browser and see readiness, extraction health, the update state
    // and live latency percentiles rendered from the CURRENT snapshot
    // (embedded once at first paint) that then self-refreshes over
    // /health + /diag. The page embeds operational diagnostics, so when
    // an API key is configured it is gated exactly like /diag; with no
    // key (private/open deployment) it stays public. Never cached.
    get("/") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        // The web dashboard is opt-in (WEARSIC_DASHBOARD=1): a personal
        // server should not host a web UI by default. /setup (cookie
        // paste) and all APIs are unaffected.
        if (!dashboardEnabled) {
            call.respond(
                HttpStatusCode.NotFound,
                ErrorResponse("Dashboard is disabled — set WEARSIC_DASHBOARD=1 and restart to enable"),
            )
            return@get
        }
        if (apiKey != null && !call.hasValidApiKey(apiKey)) {
            call.respond(HttpStatusCode.Unauthorized, ErrorResponse("Missing or invalid API key"))
            return@get
        }
        val html = dashboardHtml
        if (html.isEmpty()) {
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponse("Dashboard unavailable: web/index.html missing from this build"),
            )
            return@get
        }
        call.respondBytes(
            html
                .toString(Charsets.UTF_8)
                .replace(DASHBOARD_BOOT_TOKEN, dashboardBootJson(buildHealthResponse(), diagSnapshot()))
                .toByteArray(Charsets.UTF_8),
            ContentType.Text.Html,
        )
    }

    // /setup — paste a YouTube Music cookie (bare value or full header
    // block) to unlock liked songs and the account home feed. The page is
    // static HTML; every action it performs is API-key gated.
    get("/setup") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val html = setupHtml
        if (html.isEmpty()) {
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponse("Setup page unavailable: web/setup.html missing from this build"),
            )
            return@get
        }
        call.respondBytes(html, ContentType.Text.Html)
    }

    // /setup/status — which wizard steps are done (booleans only, no
    // secrets), so the setup page can light up its checklist without
    // needing the API key entered first.
    get("/setup/status") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respond(
            SetupStatusResponse(
                apiKeyConfigured = apiKey != null,
                cookieConfigured = YoutubeSession.hasCookie(),
                transcoderAvailable = transcoder.available,
            )
        )
    }

    // /diag — the same percentiles as /health plus the counters that
    // explain them. Verbose diagnostics are gated behind the API key
    // whenever one is configured (the dashboard at "/" follows the same
    // rule); with no key the server is a trusted private deployment.
    get("/diag") {
        if (apiKey != null && !call.hasValidApiKey(apiKey)) {
            call.respond(HttpStatusCode.Unauthorized, ErrorResponse("Missing or invalid API key"))
            return@get
        }
        call.respond(diagSnapshot())
    }

    // /ready = READINESS ("can Wearsic serve music right now?"). The
    // deeper counterpart to /health, used by `wearsic doctor` and
    // monitoring. Deliberately cheap (one indexed DB probe, in-memory
    // counters — no network, no extraction) and exposes NO secrets.
    // With an API key configured, an unauthenticated caller gets only the
    // ready boolean: the database/extractor/transcoder breakdown is
    // diagnostics and is reserved for authenticated requests.
    get("/ready") {
        val databaseOk = dbCall { database.ping() }
        // Same threshold as the self-heal watchdog: a sustained
        // consecutive-failure streak means the extraction engine is
        // broken and an update is (or should be) in flight.
        val extractorOk = healthMeter == null ||
            healthMeter.consecutiveFailures() < SelfHealOrchestrator.FAILURE_TRIGGER
        val transcoderOk = transcoder.available
        if (apiKey != null && !call.hasValidApiKey(apiKey)) {
            call.respond(ReadyLivenessResponse(ready = databaseOk && extractorOk))
            return@get
        }
        call.respond(
            ReadyResponse(
                ready = databaseOk && extractorOk,
                database = databaseOk,
                extractor = extractorOk,
                transcoder = transcoderOk,
            )
        )
    }
}

internal fun Route.historyRoutes(ctx: RouteContext) {
    val apiKey = ctx.apiKey
    val historyService = ctx.historyService

    // Listening-history events from the watch. These live outside
    // /api/* only to keep the documented /history/* paths, so the same
    // shared-secret auth is applied here explicitly.
    if (historyService != null) {
        route("/history") {
            val historyAuthLimiter = RateLimiter(permitsPerMinute = 30.0, burstCapacity = 10)
            intercept(ApplicationCallPipeline.Plugins) {
                // Ktor 3 executes route-scoped Plugins-phase interceptors
                // for ALL routes (verified against 3.6.2: /ready and
                // /health were 401-ing through this guard), so scope by
                // path explicitly — this block must only ever run for
                // /history/*.
                val historyPath = call.request.path()
                if (historyPath != "/history" && !historyPath.startsWith("/history/")) return@intercept
                if (apiKey != null) {
                    val provided = providedApiKey(
                        call.request.headers["X-Wearsic-Key"],
                        call.request.headers["Authorization"],
                    )
                    val ok = provided != null && MessageDigest.isEqual(
                        provided.toByteArray(Charsets.UTF_8),
                        apiKey.toByteArray(Charsets.UTF_8),
                    )
                    if (!ok) {
                        val peer = call.authPeerKey()
                        if (!historyAuthLimiter.tryAcquire(peer)) {
                            call.response.header(
                                "Retry-After",
                                historyAuthLimiter.retryAfterSeconds(peer).toString(),
                            )
                            call.respond(
                                HttpStatusCode.TooManyRequests,
                                ErrorResponse("Too many failed auth attempts — slow down and retry shortly"),
                            )
                        } else {
                            call.respond(HttpStatusCode.Unauthorized, ErrorResponse("Missing or invalid API key"))
                        }
                        finish()
                    }
                }
            }
            // Event bursts are small (a handful per song); this only
            // stops a runaway client.
            val historyLimiter = RateLimiter(permitsPerMinute = 120.0, burstCapacity = 60)
            post("/start") {
                if (!call.checkRateLimited(historyLimiter, apiKey, "Too many history events")) return@post
                val req = call.receive<HistoryStartRequest>()
                call.respond(historyService.onStart(req.videoId, req.lengthSec))
            }
            post("/progress") {
                if (!call.checkRateLimited(historyLimiter, apiKey, "Too many history events")) return@post
                val req = call.receive<HistoryProgressRequest>()
                call.respond(historyService.onProgress(req.videoId, req.positionSec, req.state))
            }
            post("/end") {
                if (!call.checkRateLimited(historyLimiter, apiKey, "Too many history events")) return@post
                val req = call.receive<HistoryEndRequest>()
                call.respond(historyService.onEnd(req.videoId, req.positionSec, req.reason))
            }
            get("/status") {
                call.respond(historyService.status())
            }
        }
    }
}

internal fun Route.apiSystemRoutes(ctx: RouteContext) {
    val apiKey = ctx.apiKey
    val appUpdates = ctx.appUpdates
    val phoneUpdates = ctx.phoneUpdates
    val engineUpdater = ctx.engineUpdater
    val tunnelStateDir = ctx.tunnelStateDir
    val cacheAdminLimiter = ctx.cacheAdminLimiter
    val cacheHandles = ctx.cacheHandles

    // Front-door self-test. `wearsic cloudflare verify` fetches this
    // THROUGH the permanent workers.dev address, so one request
    // proves the pieces that decide whether playback survives the
    // proxy: the API key reaches the engine, Range is forwarded,
    // the engine answers 206 + Content-Range, and the body arrives
    // intact. It is deterministic and needs no YouTube extraction.
    // 64 KiB is enough to be a real stream and small enough to be
    // instant. No user data, no secrets.
    get("/frontdoor/probe") {
        val size = FRONT_DOOR_PROBE_BYTES
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val payload = ByteArray(size) { ((it * 31 + 7) and 0xFF).toByte() }
        val range = call.request.header(HttpHeaders.Range)
        val parsed = parseProbeRange(range, size)
        if (range != null && parsed == null) {
            call.response.header(HttpHeaders.ContentRange, "bytes */$size")
            call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
            return@get
        }
        call.response.header(HttpHeaders.AcceptRanges, "bytes")
        if (parsed == null) {
            call.respondBytes(payload, ContentType.Application.OctetStream)
        } else {
            val (start, end) = parsed
            call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/$size")
            call.respondBytes(
                payload.copyOfRange(start, end + 1),
                ContentType.Application.OctetStream,
                HttpStatusCode.PartialContent,
            )
        }
    }

    // --- Wear OS app self-update -----------------------------------
    // The watch asks what build this server can offer, then downloads
    // `/api/app/download` and hands the file to the system package
    // installer. Both routes sit behind the normal /api key check and
    // serve only files chosen by AppUpdateService — never a path from
    // the request.
    get("/app/version") {
        val service = appUpdates
        if (service == null) {
            call.respond(
                AppUpdateResponse(
                    available = false,
                    error = "This server build has no app-update endpoint",
                )
            )
            return@get
        }
        val release = service.latest()
        if (release == null) {
            call.respond(
                AppUpdateResponse(
                    available = false,
                    error = service.lastError ?: "No app update is available yet",
                )
            )
            return@get
        }
        // Warm the phone's copy while the user reads the size and
        // decides: the watch's own download then comes straight off
        // this machine instead of waiting on GitHub. Serialized by
        // AppUpdateService.downloadLock, so repeated checks coalesce.
        if (release.remoteUrl != null && !release.file.isFile) {
            call.application.launch { runCatching { service.resolve() } }
        }
        call.respond(
            AppUpdateResponse(
                available = true,
                versionName = release.versionName,
                versionCode = release.versionCode,
                sizeBytes = release.sizeBytes,
                sha256 = release.sha256,
                notes = release.notes,
            )
        )
    }

    get("/app/download") {
        val service = appUpdates
        if (service == null) {
            call.respond(HttpStatusCode.NotFound, ErrorResponse("App updates are not available in this build"))
            return@get
        }
        val release = service.resolve()
        if (release == null) {
            call.respond(
                HttpStatusCode.NotFound,
                ErrorResponse(service.lastError ?: "No app update is available yet"),
            )
            return@get
        }
        call.response.header(
            HttpHeaders.ContentDisposition,
            "attachment; filename=\"Wearsic-v${release.versionName}.apk\"",
        )
        call.response.header("X-Wearsic-Sha256", release.sha256)
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respond(
            io.ktor.server.http.content.LocalFileContent(
                release.file,
                ContentType("application", "vnd.android.package-archive"),
            )
        )
    }

    // Unified update view for the phone's Update Center: server,
    // watch and phone in one key-gated round trip. Every artifact is
    // still verified individually (SHA-256, then Android's APK
    // signature check at install time).
    get("/updates/manifest") {
        val watch = appUpdates?.latest()
        val phone = phoneUpdates?.latest()
        call.respond(
            UpdateManifestResponse(
                serverVersion = ServerVersion.VERSION,
                generatedAtMillis = System.currentTimeMillis(),
                watch = UpdateArtifactDto(
                    available = watch != null,
                    versionName = watch?.versionName,
                    versionCode = watch?.versionCode ?: 0,
                    sizeBytes = watch?.sizeBytes ?: 0,
                    sha256 = watch?.sha256,
                    notes = watch?.notes,
                    downloadPath = if (watch != null) "/api/app/download" else null,
                    error = if (watch == null) {
                        appUpdates?.lastError ?: "No watch build is available yet"
                    } else null,
                ),
                phone = UpdateArtifactDto(
                    available = phone != null,
                    versionName = phone?.versionName,
                    versionCode = phone?.versionCode ?: 0,
                    sizeBytes = phone?.sizeBytes ?: 0,
                    sha256 = phone?.sha256,
                    notes = phone?.notes,
                    downloadPath = if (phone != null) "/api/updates/phone/download" else null,
                    error = if (phone == null) {
                        phoneUpdates?.lastError ?: "No phone build is available yet"
                    } else null,
                ),
            )
        )
    }

    get("/updates/phone/download") {
        val release = phoneUpdates?.latest()
        if (release == null) {
            call.respond(
                HttpStatusCode.NotFound,
                ErrorResponse(phoneUpdates?.lastError ?: "No phone update is available yet"),
            )
            return@get
        }
        call.response.header(
            HttpHeaders.ContentDisposition,
            "attachment; filename=\"Wearsic-phone-v${release.versionName}.apk\"",
        )
        call.response.header("X-Wearsic-Sha256", release.sha256)
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respond(
            io.ktor.server.http.content.LocalFileContent(
                release.file,
                ContentType("application", "vnd.android.package-archive"),
            )
        )
    }

    // Tunnel address advertised by the `wearsic cloudflare` CLI. The
    // phone's remote-access card reads it after connecting, so the
    // watch gets the public profile without retyping a URL. `url` is
    // the permanent Worker address when one is deployed; `origin` is
    // the current Quick Tunnel hostname (random per restart).
    get("/tunnel") {
        val stateFile = tunnelStateDir?.let { java.io.File(it, "cloudflare.json") }
        val obj = runCatching {
            stateFile?.takeIf { it.isFile }?.readText()?.let { raw ->
                kotlinx.serialization.json.Json.parseToJsonElement(raw)
                    as? kotlinx.serialization.json.JsonObject
            }
        }.getOrNull()
        fun field(name: String): String? =
            (obj?.get(name) as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?.takeIf { it.isNotBlank() }
        // `updated_at` is written as a JSON number (epoch seconds),
        // unlike the quoted string fields above.
        val updatedSeconds = (obj?.get("updated_at") as? kotlinx.serialization.json.JsonPrimitive)
            ?.content
            ?.toLongOrNull()
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respond(
            TunnelStatusResponse(
                url = field("url"),
                origin = field("origin"),
                worker = field("worker"),
                status = field("status"),
                updatedAtMillis = updatedSeconds?.times(1000L) ?: 0L,
            )
        )
    }

    // Cache administration: sizes only, never keys/values. Clearing
    // is the operator's escape hatch after a deploys that changes
    // ranking/metadata shapes, or when upstream data looks stuck.
    // In-memory metadata caches only — transcoded-audio files on
    // disk are untouched. Behind the /api key check like every
    // other route in this block; the clear is rate-limited because
    // each flush forces fresh upstream extraction work.
    get("/cache/status") {
        call.respond(
            CacheStatusResponse(
                caches = cacheHandles.mapValues { (_, handle) ->
                    CacheStatDto(size = handle.size, maxSize = handle.maxSize)
                }
            )
        )
    }
    post("/cache/clear") {
        if (!call.checkRateLimited(cacheAdminLimiter, apiKey, "Too many cache flushes; slow down and retry shortly")) {
            return@post
        }
        val name = call.request.queryParameters["name"]?.trim()?.takeIf { it.isNotEmpty() }
        if (name == null) {
            val cleared = cacheHandles.mapValues { (_, handle) -> handle.clear() }
            call.respond(CacheClearResponse(cleared = cleared, total = cleared.values.sum()))
        } else {
            val handle = cacheHandles[name]
            if (handle == null) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ErrorResponse(
                        "Unknown cache '$name' — valid caches: " +
                            cacheHandles.keys.sorted().joinToString(", ")
                    ),
                )
                return@post
            }
            val removed = handle.clear()
            call.respond(CacheClearResponse(cleared = mapOf(name to removed), total = removed))
        }
    }

    // ---- Phone-app control: "Fix server" ----
    // Triggers the same signed check+stage the self-heal orchestrator
    // would run, on demand, so the phone can repair an external
    // server without shell access. The supervisor applies a staged
    // update on its next restart; nothing here bypasses signature
    // verification (EngineUpdater rejects unsigned packages).
    post("/admin/engine/update") {
        if (!call.checkRateLimited(cacheAdminLimiter, apiKey, "Too many update checks; slow down and retry shortly")) {
            return@post
        }
        val updater = engineUpdater
        if (updater == null) {
            call.respond(HttpStatusCode.NotFound, ErrorResponse("Engine updates are not available in this build"))
            return@post
        }
        val update = updater.checkForUpdate()
        if (update == null) {
            call.respond(
                EngineUpdateResponse(
                    available = false,
                    error = updater.lastCheckError ?: "Already up to date",
                    latestKnownVersion = updater.latestKnownVersion,
                )
            )
            return@post
        }
        val staged = updater.downloadAndStage(update)
        call.respond(
            EngineUpdateResponse(
                available = true,
                version = update.version,
                staged = staged != null,
                notes = update.notes,
                latestKnownVersion = updater.latestKnownVersion,
                error = if (staged == null) updater.lastCheckError ?: "Staging failed (see server log)" else null,
            )
        )
    }
}
