package com.wearsic.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.selects.select
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamExtractor
import org.schabi.newpipe.extractor.exceptions.AccountTerminatedException
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.PaidContentException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.slf4j.LoggerFactory
import java.net.URI
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Extracted verbatim from YoutubeGateway.kt (bottom-of-file parsing/ranking helpers).
/**
 * Extracts the session visitor id from YouTube's `sw.js_data` blob — a
 * `)]}'`-prefixed JSON array in which the id is the first long string
 * starting with "Cg". Real ids contain URL-encoded bytes (e.g. `%2F`), so
 * the only shape checks are the prefix, a sane length, and no whitespace.
 * Null when absent.
 */
internal fun visitorDataFrom(body: String): String? {
    val start = body.indexOf('[')
    if (start < 0) return null
    val root = runCatching { Json.parseToJsonElement(body.substring(start)) }.getOrNull() ?: return null
    fun find(e: JsonElement): String? = when (e) {
        is JsonArray -> e.firstNotNullOfOrNull { find(it) }
        is JsonPrimitive -> e.contentOrNull?.takeIf { s ->
            s.startsWith("Cg") && s.length >= 30 && s.none { it.isWhitespace() }
        }
        else -> null
    }
    return find(root)
}

/**
 * Pops the next rotation ticket from [queue] honouring byte-compatibility.
 *
 * - The same itag ALWAYS wins: byte offsets only encode the same timeline
 *   within the identical encoding, so a resumed stream must never switch
 *   itags (that would jump the audio to a different position).
 * - When [requireCompatible] is set and no same-itag ticket exists, the
 *   queue is left untouched and null is returned: the caller aborts
 *   instead of corrupting a live stream. Itag 0 (extractor-resolved
 *   targets) falls back to container MIME equality — the best available
 *   handle — before giving up.
 * - Without the compatibility requirement (nothing streamed yet), any
 *   ticket is acceptable.
 */
internal fun selectCompatibleTicket(
    queue: ArrayDeque<YoutubeGateway.LeanAudio>,
    preferItag: Int,
    preferMime: String?,
    requireCompatible: Boolean,
): YoutubeGateway.LeanAudio? {
    if (preferItag != 0) {
        val idx = queue.indexOfFirst { it.itag == preferItag }
        if (idx >= 0) return queue.removeAt(idx)
    }
    if (requireCompatible) {
        if (preferItag == 0 && preferMime != null) {
            val prefix = preferMime.substringBefore(';').trim()
            val idx = queue.indexOfFirst { it.mimeType.substringBefore(';').trim() == prefix }
            if (idx >= 0) return queue.removeAt(idx)
        }
        return null
    }
    return queue.removeFirstOrNull()
}

/**
 * Merges tickets from [fresh] into [existing], skipping URLs already known
 * and never exceeding [maxSize]. Appends by default; [prepend] puts the
 * fresh tickets at the HEAD (in their original order) so the next pop
 * prefers them — used for extractor tickets, which are the proven-unwalled
 * rotation source on throttled networks. Returns how many were added.
 */
internal fun mergeTickets(
    existing: ArrayDeque<YoutubeGateway.LeanAudio>,
    fresh: List<YoutubeGateway.LeanAudio>,
    maxSize: Int,
    prepend: Boolean = false,
): Int {
    if (fresh.isEmpty()) return 0
    val known = existing.mapTo(HashSet()) { it.url }
    var added = 0
    for (t in if (prepend) fresh.asReversed() else fresh) {
        if (existing.size >= maxSize) break
        if (!known.add(t.url)) continue
        if (prepend) existing.addFirst(t) else existing.addLast(t)
        added++
    }
    return added
}

/**
 * Client families whose raw URLs are live-verified to stream WHOLE songs
 * (no ~1 MB transfer wall): VISIONOS player URLs and extractor-built URLs
 * (which carry the deobfuscated `n`). Everything else (IOS, ANDROID_VR,
 * unknown) is wall-prone and gets the background extractor-ticket warm when
 * played.
 */
// Internal: also used by YoutubeGateway's resolve path.
internal fun isWallSafeClient(client: String): Boolean =
    client.equals("VISIONOS", ignoreCase = true) || client.equals("extractor", ignoreCase = true)

/**
 * The target the proxy streams from — one audio file, resolved from either a
 * lean player response, the extractor, or a rotation ticket.
 */
data class StreamTarget(
    val url: String,
    val mimeType: String,
    val itag: Int = 0,
    /**
     * Known byte length (0 = unknown). Lean resolutions carry it from the
     * player response so the proxy does not pay a length-probe round trip
     * before the first byte; extractor resolutions probe as before.
     */
    val contentLength: Long = 0L,
    /**
     * True when this URL's client family is known to hit the CDN's ~1 MB
     * transfer wall mid-song (IOS/VR/unknown). VISIONOS URLs are
     * live-verified wall-free and must NOT trigger the extractor warm —
     * that background extraction competes with the playback download and
     * showed up as slow tap-to-play on a real watch.
     */
    val needsExtractorWarm: Boolean = false,
)

/** Cache entry: the resolved CDN URL plus its expiry (URLs expire upstream). */
data class CachedStreamTarget(val target: StreamTarget, val expiresAtMillis: Long)

/** Extracts an 11-char YouTube video id from a full watch/short URL. */
private val VIDEO_ID_IN_URL_RES = listOf(
    Regex("[?&]v=([a-zA-Z0-9_-]{11})"),
    Regex("youtu\\.be/([a-zA-Z0-9_-]{11})"),
    Regex("/shorts/([a-zA-Z0-9_-]{11})"),
)
private val NON_ALNUM_SPLIT_RE = Regex("[^a-z0-9]+")

internal fun extractVideoId(url: String?): String? {
    if (url.isNullOrBlank()) return null
    for (re in VIDEO_ID_IN_URL_RES) {
        re.find(url)?.let { return it.groupValues[1] }
    }
    return null
}

/**
 * Picks the SHARPEST thumbnail from NewPipeExtractor's Image list (the
 * largest one). The old min-height pick grabbed the 60px icon, which the
 * watch then displayed upscaled — the single biggest source of the
 * "blurry, cheap" artwork look.
 */
internal fun bestThumbnailUrl(thumbnails: List<Image>?): String? =
    thumbnails?.maxByOrNull { it.height.takeIf { h -> h > 0 } ?: 0 }?.url
        ?: thumbnails?.firstOrNull()?.url

/** Splits [text] into lowercase alphanumeric tokens ("AC/DC — Live!" -> ac dc live). */
// Internal: also used by YoutubeGateway's ranking code (same package, other file
// since this extraction).
internal fun queryTokens(text: String): Set<String> =
    text.lowercase()
        .split(NON_ALNUM_SPLIT_RE)
        .filter { it.isNotBlank() }
        .toSet()

/**
 * True when [album]'s uploader matches the query meaningfully enough to
 * count as an "uploader-side hit" for the album search.
 *
 * An uploader that merely ECHOES the query (same normalized token set as
 * the query — e.g. "Starboy" by "Starboy") adds no signal: it is usually
 * the same-named auto-single page or a publisher named after the song.
 * It must not be treated as a real artist match, because doing so would
 * suppress the dominant-artist cross-reference and bury the canonical
 * album under the namesake.
 */
internal fun hasMeaningfulUploaderMatch(keyTokens: Set<String>, album: AlbumDto): Boolean {
    val u = queryTokens(album.uploader)
    if (u.isEmpty()) return false
    if (!keyTokens.any { it in u }) return false
    // Degenerate: uploader == query. Not meaningful.
    if (u.size == keyTokens.size && u.containsAll(keyTokens)) return false
    return true
}

/**
 * Album search relevance ranking.
 *
 * YouTube's "music_albums" search is name-fuzzy and happily returns
 * same-named albums by completely different artists/publishers. Ranking:
 *
 *  1. If ANY result contains every query token across name + uploader
 *     (e.g. "Thriller Michael Jackson"), those fully-matching albums are the
 *     answer set — the wrong-artist namesakes are dropped entirely.
 *  2. Otherwise fall back to partial scoring (name matches weigh more than
 *     uploader matches, exact normalized name match leads) and trim results
 *     that share no token at all with the query.
 *  3. If NOTHING matches the query (fuzzy/other-script queries), keep the
 *     original order — never nuke the result page over an imperfect query.
 *  4. Among score ties, an uploader that echoes the query word-for-word is
 *     demoted (same-named auto-single pages carry no artist identity).
 */
internal fun rankAlbums(
    query: String,
    albums: List<AlbumDto>,
    dominantArtist: String? = null,
): List<AlbumDto> {
    val qTokens = queryTokens(query)
    if (albums.isEmpty() || qTokens.isEmpty()) return albums

    fun nameTokensOf(a: AlbumDto) = queryTokens(a.name)
    fun uploaderTokensOf(a: AlbumDto) = queryTokens(a.uploader)
    fun scoreOf(a: AlbumDto): Int {
        val name = nameTokensOf(a)
        val uploader = uploaderTokensOf(a)
        var score = qTokens.count { it in name } * 2 + qTokens.count { it in uploader }
        if (name == qTokens) score += 4 // exact normalized album-name match
        return score
    }

    val fullyMatching = albums.filter { a ->
        val all = nameTokensOf(a) + uploaderTokensOf(a)
        qTokens.all { it in all }
    }
    val pool = if (fullyMatching.isNotEmpty()) fullyMatching else albums
    val best = pool.maxOf { scoreOf(it) }
    if (best <= 0) return albums

    // When the query carries an artist-ish token (people names usually are
    // the LAST tokens), break score ties by how much of the uploader matches
    // — that is what separates the real "Kesariya" album by Arijit Singh
    // from same-named uploads by random publishers.
    fun uploaderShareOf(a: AlbumDto): Float {
        val u = uploaderTokensOf(a)
        if (u.isEmpty()) return 0f
        return qTokens.count { it in u }.toFloat() / u.size
    }

    // YouTube Music album search returns auto-generated SINGLE pages for a
    // bare song-title query: the album name equals the song, there is ONE
    // track, and the publisher is unverified. A real album is a multi-track
    // page (and usually artist-channel verified). So among equal-score
    // candidates: multi-track albums first, then track count, then verified
    // uploader, then uploader-token share.
    fun multiTrackTier(a: AlbumDto): Int = if (a.trackCount > 1) 1 else 0

    // When the track search found a dominant artist, albums whose uploader
    // carries that artist's tokens are tier 1 — that is how the REAL
    // "Kesariya" album by Arijit Singh beats a dozen same-named auto-singles.
    val artistTokens = dominantArtist?.let(::queryTokens).orEmpty()
    fun artistTier(a: AlbumDto): Int {
        if (artistTokens.isEmpty()) return 0
        val u = uploaderTokensOf(a)
        // ALL artist tokens must be present in the uploader: "Arijit Singh"
        // should match the official album but NOT "Suraaj Singh" or
        // "Shashwat Singh" (shared surname token only).
        return if (u.isNotEmpty() && artistTokens.all { it in u }) 1 else 0
    }

    // A same-named auto-single page's uploader literally repeats the query
    // ("Starboy" by "Starboy"). It carries no artist identity — demote it
    // ahead of the uploader-share tiebreak so a distinct uploader wins ties.
    fun echoUploaderPenalty(a: AlbumDto): Int =
        if (uploaderTokensOf(a) == qTokens) 1 else 0

    return pool
        .filter { scoreOf(it) > 0 }
        .sortedWith(
            // When a dominant artist was found (bare song-title query where
            // every candidate is an unverified auto-single), that artist's
            // album must lead regardless of name-length scoring — the exact-
            // name bonus would otherwise keep letting one-track publisher
            // junk beat the real multi-track album.
            compareByDescending<AlbumDto> { artistTier(it) }
                .thenByDescending { scoreOf(it) }
                .thenByDescending { multiTrackTier(it) }
                .thenByDescending { it.trackCount }
                .thenByDescending { it.uploaderVerified }
                .thenByDescending { -echoUploaderPenalty(it) }
                .thenByDescending { uploaderShareOf(it) }
        )
}
