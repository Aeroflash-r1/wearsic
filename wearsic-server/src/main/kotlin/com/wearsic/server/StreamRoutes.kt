package com.wearsic.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.launch
import io.ktor.server.routing.Route

internal fun Route.apiStreamRoutes(ctx: RouteContext) {
    val apiKey = ctx.apiKey
    val streamLimiter = ctx.streamLimiter
    val prewarmLimiter = ctx.prewarmLimiter
    val metaLimiter = ctx.metaLimiter
    val searchOrchestrator = ctx.searchOrchestrator
    val audioProxy = ctx.audioProxy
    val gateway = ctx.gateway
    val database = ctx.database
    val backgroundScope = ctx.backgroundScope
    val loudnessSlots = ctx.loudnessSlots
    val loudnessInFlight = ctx.loudnessInFlight
    val loudnessAnalyzer = ctx.loudnessAnalyzer

    get("/stream/{videoId}") {
        val requestedId = call.parameters["videoId"]!!
        if (!call.checkRateLimited(streamLimiter, apiKey, "Too many stream requests; slow down and retry shortly")) {
            return@get
        }
        // YTM search ids are already real YouTube videoIds -
        // usually stream-prefetched at search time. Legacy `it:<id>`
        // ids from pre-1.5 builds resolve via the persisted match
        // store. Real YouTube ids (related/playlist) pass through.
        val realVideoId = searchOrchestrator.resolveStreamVideoId(requestedId)
        if (realVideoId == null) {
            call.respond(
                HttpStatusCode.NotFound,
                ErrorResponse("Could not match '$requestedId' to a playable source")
            )
            return@get
        }
        searchOrchestrator.withForegroundPlayback {
            audioProxy.handle(call, realVideoId)
        }
    }

    // Resolve a track ahead of playback WITHOUT streaming audio. The
    // watch calls this on tap and for the next queue item (replacing
    // the old `Range: bytes=0-0` stream probe, which relayed a whole
    // song over Tailscale Funnel before noticing the client left).
    get("/prewarm/{videoId}") {
        val requestedId = call.parameters["videoId"]!!
        if (!call.checkRateLimited(prewarmLimiter, apiKey, "Too many warm-up requests; slow down and retry shortly")) {
            return@get
        }
        if (searchOrchestrator.prewarm(requestedId)) {
            call.respond(PrewarmResponse(ready = true))
        } else {
            call.respond(
                HttpStatusCode.NotFound,
                ErrorResponse("Could not match '$requestedId' to a playable source")
            )
        }
    }

    // EBU R128 loudness: stored measurement → gain for the watch's
    // LoudnessEnhancer. Unknown tracks 404 while a background
    // measurement runs (lean resolve + capped ffmpeg analysis,
    // yielding to foreground playback); the next ask succeeds and
    // the row is cached in SQLite forever.
    get("/loudness/{videoId}") {
        if (!call.checkRateLimited(metaLimiter, apiKey, "Too many loudness requests; slow down and retry shortly")) {
            return@get
        }
        val videoId = call.parameters["videoId"]!!
        if (!YoutubeGateway.VIDEO_ID_RE.matches(videoId)) {
            call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid video id"))
            return@get
        }
        val stored = dbCall { database.getLoudness(videoId) }
        if (stored != null) {
            call.respond(
                LoudnessResponse(
                    videoId = videoId,
                    integratedLufs = stored.integratedLufs,
                    truePeakDb = stored.truePeakDb,
                    gainDb = stored.gainDb,
                )
            )
            return@get
        }
        // Deduplicate: repeated misses for the same track while one
        // measurement is queued/running must not spawn more work.
        if (loudnessInFlight.add(videoId)) {
            backgroundScope.launch {
                try {
                    loudnessSlots.withPermit {
                        if (searchOrchestrator.foregroundDemand() > 0) return@withPermit
                        val target = gateway.streamTarget(videoId, allowExtraction = false) ?: return@withPermit
                        // SSRF guard: the resolved URL goes to ffmpeg, so
                        // it must pass the same allow-list as the proxy.
                        if (!audioProxy.upstreamGuard.isAllowed(target.url)) {
                            bootLog.warn("loudness {}: resolved URL rejected by upstream guard", videoId)
                            return@withPermit
                        }
                        val measurement = loudnessAnalyzer.measure(target.url) ?: return@withPermit
                        val gain = measurement.gainDb()
                        dbCall {
                            database.putLoudness(
                                videoId,
                                LoudnessEntry(
                                    integratedLufs = measurement.integratedLufs,
                                    truePeakDb = measurement.truePeakDb,
                                    gainDb = gain,
                                    measuredAtMillis = System.currentTimeMillis(),
                                ),
                            )
                        }
                        bootLog.info(
                            "loudness {}: {} LUFS, TP {} dB, gain {} dB",
                            videoId, measurement.integratedLufs, measurement.truePeakDb, gain,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    bootLog.warn("loudness {} failed: {}", videoId, e.message)
                } finally {
                    loudnessInFlight.remove(videoId)
                }
            }
        }
        call.respond(HttpStatusCode.NotFound, ErrorResponse("Loudness not measured yet"))
    }
}
