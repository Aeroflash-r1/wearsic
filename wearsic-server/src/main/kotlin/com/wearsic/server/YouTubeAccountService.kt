package com.wearsic.server

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("account")

/**
 * YouTube Music account features on top of the existing cookie session:
 * identity, liked songs and the home feed.
 *
 * The cookie is the SAME one [YoutubeSession] already stores for search and
 * playback - there is deliberately no second credential store. A signed-out
 * (or expired) cookie still gets a guest home feed from YouTube, so
 * [validate] treats "no account name in the response" as signed out rather
 * than trusting HTTP 200.
 *
 * Everything here is read-only: no likes, no playlist edits, no writes back
 * to the account. Parsing is pure and unit-tested against recorded fixtures.
 */
class YouTubeAccountService(
    /** HTTP transport seam: tests inject canned responses, production uses the JDK client. */
    private val postJson: (suspend (url: String, body: String, cookie: String?) -> String)? = null,
    /** Clock seam for the status cache. */
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * Artist-name → channel-id hint from recently parsed search rows
     * ([YTMusicService.cachedArtistChannelId], wired in main). Lets opening
     * an artist by a just-searched row's name skip the resolution search
     * entirely. Null in tests that exercise the search path directly.
     */
    private val artistChannelHint: ((String) -> String?)? = null,
) {

    companion object {
        const val BROWSE_URL = "https://music.youtube.com/youtubei/v1/browse"
        const val HOME_BROWSE_ID = "FEmusic_home"
        /** The YT Music app's "Mix for you" page (curated mix cards). */
        const val MIXED_FOR_YOU_BROWSE_ID = "FEmusic_mixed_for_you"
        /** The account's own playlists live on this library shelf. */
        const val PLAYLISTS_BROWSE_ID = "FEmusic_liked_playlists"
        /** The account's saved/subscribed artists. */
        const val ARTISTS_BROWSE_ID = "FEmusic_library_corpus_artists"
        const val ACCOUNT_MENU_URL = "https://music.youtube.com/youtubei/v1/account/account_menu"
        /** The YouTube Music "Liked songs" playlist id, browsed as VL + LM. */
        const val LIKED_BROWSE_ID = "VLLM"

        /** A cookie check is reused for this long unless someone forces one. */
        const val STATUS_TTL_MS: Long = 5 * 60 * 1000L
        private const val MIXES_PAGE_TTL_MS: Long = 300_000L
        private const val ARTIST_RESOLVE_TTL_MS: Long = 10 * 60 * 1000L

        /**
         * Home page reuse window: Home, Mixes and shelves open together.
         * 5 min (like status/mixes): a 60s window made every return to
         * Home re-extract over the phone's uplink, which reads as
         * everything-is-slow on a congested link. The explicit refresh
         * action still bypasses via invalidateHomePage().
         */
        private const val HOME_PAGE_TTL_MS = 300_000L

        private const val REQUEST_TIMEOUT_MS = 8_000L
        private const val MAX_PAGES = 4
        /** Retries for transient YouTube failures (429/5xx/socket). */
        internal const val UPSTREAM_MAX_RETRIES = 3

        /**
         * Google's cookie-auth proof: SAPISIDHASH is
         * `"<ms>_" + sha1("<ms> <SAPISID> <origin>")`. The web app computes it
         * in JS; without it the API answers as a guest even with a valid
         * cookie (verified against ytmusicapi's implementation).
         */
        /**
         * Builds Google's SAPISIDHASH proof for [origin].
         *
         * [timestamp] is embedded verbatim in the header. Google's browser
         * auth (and the ytmusicapi control) uses SECONDS; the browse path
         * passes milliseconds, which those endpoints accept. The caller
         * picks the unit.
         */
        internal fun sapisidHash(cookie: String, origin: String, timestamp: Long): String? {
            val sapisid = cookie.split(';')
                .map { it.trim() }
                .firstOrNull { it.startsWith("SAPISID=", ignoreCase = true) }
                ?.substringAfter('=')
                ?.takeIf { it.isNotBlank() }
                ?: return null
            val payload = "$timestamp $sapisid $origin"
            val digest = java.security.MessageDigest.getInstance("SHA-1")
                .digest(payload.toByteArray(Charsets.UTF_8))
            val hex = digest.joinToString("") { "%02x".format(it) }
            return "SAPISIDHASH ${timestamp}_$hex"
        }

        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:88.0) Gecko/20100101 Firefox/88.0"

        private val DURATION_REGEX = Regex("""^(\d+:)?\d{1,3}:\d{2}$""")
        // Hot path: id validation and row-metadata checks run on every parsed
        // row. Compile once instead of once per row.
        private val ACC_BROWSE_ID_RE = Regex("[A-Za-z0-9_-]{2,120}")
        private val ACC_VIDEO_ID_RE = Regex("[A-Za-z0-9_-]{5,20}")
        private val ACC_CHANNEL_ID_RE = Regex("^UC[A-Za-z0-9_-]{20,}$")
        private val ACC_LIST_PARAM_RE = Regex("""[?&]list=([A-Za-z0-9_-]{2,120})""")
        private val ACC_STREAM_SUFFIX_RE = Regex("=[swh]\\d[^/]*$")
        private val ACC_ALBUM_NOISE_RE = Regex("(?i)\\b(albums?|singles?|eps?|releases?)\\b")
        private val ACC_VL_BROWSE_ID_RE = Regex(""""browseId"\s*:\s*"(VL[A-Za-z0-9_-]{2,120})"""")
        private val ACC_VIEWS_PLAYS_RE =
            Regex("""^[\d.,]+\s*[KMB]?\s+(views?|plays?)$""", RegexOption.IGNORE_CASE)
        private val ACC_LIKES_RE =
            Regex("""^[\d.,]+\s*[KMB]?\s+likes?$""", RegexOption.IGNORE_CASE)
        private val ACC_DATE_DMY_RE = Regex("""^\d{1,2}\s+[A-Za-z]{3}\s+\d{4}$""")
        private val ACC_DATE_MDY_RE = Regex("""^[A-Za-z]{3}\s+\d{1,2},\s+\d{4}$""")

        /**
         * Accepts any of the common cookie export shapes and returns just the
         * cookie string:
         *  - a bare cookie ("SID=...; HSID=...")
         *  - a full header block pasted from DevTools ("Cookie: SID=...")
         *  - a JSON export (EditThisCookie / Cookie-Editor arrays, Playwright
         *    storage state, or a flat {"SID": "..."} map)
         *  - a Netscape cookies.txt file (including #HttpOnly_ lines)
         *
         * Everything else in the paste (Authorization, User-Agent, …) is
         * dropped: the account endpoints are read-only and need only the
         * cookie.
         */
        internal fun normalizeCookie(raw: String): String? {
            val text = raw.trim().removeSurrounding("\"")
            if (text.isEmpty()) return null
            val value = cookieFromJson(text)
                ?: cookieFromNetscape(text)
                ?: text.lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.startsWith("cookie:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim()
                ?: text.takeIf { !it.contains(": ") && !it.contains('\n') }
            val cleaned = value?.trim()?.removeSuffix(";")?.trim()
            if (cleaned.isNullOrEmpty()) return null
            // A cookie without SID/SAPISID is a visitor cookie, not a login;
            // saving it would silently show a guest home feed.
            val looksLoggedIn = cleaned.contains("SID=") ||
                cleaned.contains("SAPISID=") ||
                cleaned.contains("__Secure-1PSID=") ||
                cleaned.contains("__Secure-3PSID=")
            return cleaned.takeIf { looksLoggedIn }
        }

        private val cookieJson = Json { isLenient = true; ignoreUnknownKeys = true }

        private fun isCookieDomain(domain: String?): Boolean =
            domain.isNullOrBlank() ||
                domain.contains("youtube.com") ||
                domain.contains("google.com")

        /** Cookie pairs out of a JSON export, or null when the text is not JSON. */
        private fun cookieFromJson(text: String): String? {
            if (!text.startsWith("{") && !text.startsWith("[")) return null
            val root = runCatching { cookieJson.parseToJsonElement(text) }.getOrNull() ?: return null
            val pairs = LinkedHashMap<String, String>()
            fun JsonObject.str(key: String): String? =
                get(key)?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
            fun add(name: String?, value: String?, domain: String?) {
                if (name.isNullOrBlank() || value == null || !isCookieDomain(domain)) return
                pairs.putIfAbsent(name, value)
            }
            fun walk(element: kotlinx.serialization.json.JsonElement) {
                when (element) {
                    is JsonObject -> {
                        val name = element.str("name")
                        val value = element.str("value")
                        if (name != null && value != null) {
                            add(name, value, element.str("domain"))
                        } else if (element.isNotEmpty() &&
                            element.values.all { it is kotlinx.serialization.json.JsonPrimitive }
                        ) {
                            // Flat map: {"SID": "abc", "HSID": "def"}
                            for ((name2, v) in element) {
                                runCatching { v.jsonPrimitive.content }.getOrNull()?.let { value2 ->
                                    add(name2, value2, null)
                                }
                            }
                        } else {
                            element.values.forEach { walk(it) }
                        }
                    }
                    is kotlinx.serialization.json.JsonArray -> element.forEach { walk(it) }
                    else -> Unit
                }
            }
            walk(root)
            return pairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
                .takeIf { it.isNotEmpty() }
        }

        /** Cookie pairs out of a Netscape cookies.txt export, or null. */
        private fun cookieFromNetscape(text: String): String? {
            if (!text.contains('\t')) return null
            val pairs = text.lineSequence()
                .map { line ->
                    // Browser exports prefix HttpOnly cookies with
                    // "#HttpOnly_" while still tab-separating the fields.
                    if (line.startsWith("#HttpOnly_")) line.removePrefix("#HttpOnly_")
                    else line
                }
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .mapNotNull { line ->
                    val fields = line.split('\t')
                    if (fields.size < 7) return@mapNotNull null
                    if (!isCookieDomain(fields[0])) return@mapNotNull null
                    fields[5] to fields[6]
                }
                .toList()
            return pairs.joinToString("; ") { "${it.first}=${it.second}" }
                .takeIf { it.isNotEmpty() }
        }

        internal fun parseDurationToMs(text: String): Long {
            val parts = text.split(":").map { it.toLongOrNull() ?: return 0L }
            if (parts.size !in 2..3 || parts.any { it < 0 }) return 0L
            val seconds = if (parts.size == 2) parts[0] * 60 + parts[1]
            else parts[0] * 3600 + parts[1] * 60 + parts[2]
            return seconds * 1000
        }
    }

    @Serializable
    data class AccountStatus(
        val hasCookie: Boolean,
        val connected: Boolean = false,
        val accountName: String? = null,
        /** Profile avatar from the account menu, sized for a watch. */
        val accountThumbnail: String? = null,
        val checkedAtMillis: Long = 0,
        val error: String? = null,
        /** Browser account index the cookie belongs to (authuser). */
        val authUser: Int = 0,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * Short-lived shared Home page body. Home, Mixes and the shelf feed all
     * browse FEmusic_home, and the watch asks for them in one burst: without
     * this the phone fetched and parsed the SAME large page several times per
     * hub open. Keyed by authUser AND the cookie in force, so a new login can
     * never read the previous account's page.
     */
    private val homePages = TtlLoaderCache<String, String>(2)

    /**
     * The "Mixed for you" grid, shared by every `/account/mixes` call for
     * [MIXES_PAGE_TTL_MS]. The watch asks for the first page when Mix opens
     * and a bigger page on "Show more"; without this cache that was two
     * identical YouTube browse round trips ~seconds apart.
     */
    private val mixedForYouPages = TtlLoaderCache<String, String>(2)

    /**
     * Artist-name → channel-candidate resolution. The route cache already
     * covers repeat opens of the same page, but a cache clear, a different
     * limit, or a re-open after the page cache was flushed re-paid the
     * search round trip (~0.8s) every time. Channel ids for a name do not
     * change minute-to-minute, so 10 minutes of reuse is safe.
     */
    private val artistResolveCache = BoundedCache<String, Pair<Long, List<String>>>(64)

    /**
     * Drops the short-lived shared Home copy. A USER-initiated refresh must
     * reach YouTube instead of being answered by the 60s cache (the "pull to
     * refresh does nothing" report).
     */
    fun invalidateHomePage() = homePages.clear()

    /** Cache-admin handles (see ServerCaches.kt). */
    internal fun cacheHandles(): Map<String, CacheHandle> = mapOf(
        "account-home" to homePages.handle(),
        "account-mixes" to mixedForYouPages.handle(),
        "artist-resolve" to artistResolveCache.handle(),
    )

    private suspend fun homePage(cookie: String, authUser: Int = YoutubeSession.authUser): String {
        val key = "$authUser:${cookieCacheKey(cookie)}"
        return homePages.getOrLoad(key, HOME_PAGE_TTL_MS) {
            browse(HOME_BROWSE_ID, continuation = null, cookie = cookie, authUser = authUser)
        }
    }

    @Volatile private var cachedStatus: AccountStatus? = null
    @Volatile private var cachedAt: Long = 0

    /** Last known status without touching the network. */
    fun cachedStatus(): AccountStatus =
        cachedStatus ?: AccountStatus(hasCookie = YoutubeSession.hasCookie())

    /**
     * Checks the stored cookie against YouTube Music. Cached for
     * [STATUS_TTL_MS]; [force] bypasses the cache (after a cookie change).
     */
    suspend fun validate(force: Boolean = false): AccountStatus {
        val cookie = YoutubeSession.cookie
            ?: return AccountStatus(hasCookie = false).also { cache(it) }
        val cached = cachedStatus
        if (!force && cached != null && now() - cachedAt < STATUS_TTL_MS) return cached
        return check(cookie).also { cache(it) }
    }

    /**
     * Checks a CANDIDATE cookie without touching the stored session, so a
     * bad paste can never overwrite a working login.
     */
    suspend fun validateCookie(candidate: String): AccountStatus = check(candidate)

    private suspend fun check(cookie: String): AccountStatus {
        val started = System.currentTimeMillis()
        val status = try {
            coroutineScope {
                // A browser signed into several Google accounts needs the right
                // X-Goog-AuthUser; try the remembered index first, then 0..3.
                val candidates = (listOf(YoutubeSession.authUser) + (0..3)).distinct()
                // One account-menu body answers BOTH "is this signed in?" and
                // "what is the avatar?" - memoised so a check never fetches it twice.
                val menuBodies = HashMap<Int, String?>()
                var found: AccountStatus? = null
                var lastError: String? = null

                // Phase 1: the remembered index, with the avatar request
                // started alongside it (independent of the Home browse), so
                // the common connected path costs one round trip, not two.
                val firstAuthUser = candidates.first()
                val menuJob = async { accountMenuBody(cookie, firstAuthUser, menuBodies) }
                val firstBody = browse(HOME_BROWSE_ID, continuation = null, cookie = cookie, authUser = firstAuthUser)
                val firstName = findAccountName(json.parseToJsonElement(firstBody))
                if (firstName != null) {
                    val menu = menuJob.await()
                    found = AccountStatus(
                        hasCookie = true,
                        connected = true,
                        accountName = firstName,
                        accountThumbnail = menu?.let { findAccountThumbnail(json.parseToJsonElement(it)) },
                        checkedAtMillis = now(),
                        authUser = firstAuthUser,
                    )
                } else {
                    // Let the speculative fetch finish so the memo is filled
                    // before the fallback below reads it (it has usually
                    // completed by the time Home answers).
                    menuJob.await()
                    // Phase 2: the remaining indices IN PARALLEL. Sequentially,
                    // the worst case — an expired/guest cookie answering 200
                    // guest pages for every index — cost up to five
                    // back-to-back round trips plus retry backoffs (the 5.7s
                    // account.check samples). Results are consumed in
                    // candidate order and an upstream exception aborts the
                    // check exactly like the sequential loop did, so outcomes
                    // are unchanged; only the waiting shrinks. The menu memo
                    // is only touched after this fan-out, from this coroutine.
                    val probes = candidates.drop(1).map { authUser ->
                        async {
                            runCatching {
                                val body = browse(HOME_BROWSE_ID, continuation = null, cookie = cookie, authUser = authUser)
                                authUser to findAccountName(json.parseToJsonElement(body))
                            }
                        }
                    }
                    for (probe in probes) {
                        val (authUser, name) = probe.await().getOrThrow()
                        if (name != null) {
                            val menu = accountMenuBody(cookie, authUser, menuBodies)
                            found = AccountStatus(
                                hasCookie = true,
                                connected = true,
                                accountName = name,
                                accountThumbnail = menu?.let { findAccountThumbnail(json.parseToJsonElement(it)) },
                                checkedAtMillis = now(),
                                authUser = authUser,
                            )
                            break
                        }
                    }
                    if (found == null) {
                        lastError = "Cookie is not signed in to YouTube Music " +
                            "(expired, incomplete, or exported from a signed-out/incognito window)"
                    }
                }
                // Some accounts omit the account name from Home while their
                // library is perfectly usable. The liked playlist is the real
                // proof: a guest is refused with a sign-in prompt, a member gets
                // the shelf (even when empty). Only claim a problem when the
                // library is refused too.
                found ?: coroutineScope {
                    // Independent probes: run them together instead of
                    // library -> menu -> menu (three sequential round trips).
                    val libraryDeferred = async { libraryAvailable(cookie, 0) }
                    val menuDeferred = async { accountMenuBody(cookie, 0, menuBodies) }
                    val library = libraryDeferred.await()
                    val menu = menuDeferred.await()
                    val resolved = if (library) {
                        AccountStatus(
                            hasCookie = true,
                            connected = true,
                            accountName = null,
                            checkedAtMillis = now(),
                        )
                    } else if (menu != null &&
                        menu.contains("multiPageMenuRenderer") && !menu.contains("signInEndpoint")
                    ) {
                        AccountStatus(
                            hasCookie = true,
                            connected = true,
                            accountName = null,
                            checkedAtMillis = now(),
                            error = "Signed in, but YouTube refused the music library",
                        )
                    } else {
                        AccountStatus(
                            hasCookie = true,
                            connected = false,
                            checkedAtMillis = now(),
                            error = lastError,
                        )
                    }
                    // The avatar lives in the account menu, independent of where
                    // the connection was proven (the name is often absent).
                    if (resolved.connected && resolved.accountThumbnail == null) {
                        resolved.copy(
                            accountThumbnail = menu?.let { findAccountThumbnail(json.parseToJsonElement(it)) }
                        )
                    } else {
                        resolved
                    }
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            AccountStatus(
                hasCookie = true,
                connected = false,
                checkedAtMillis = now(),
                error = (e.message ?: e.javaClass.simpleName).take(160),
            )
        }
        LatencyMetrics.record("account.check", System.currentTimeMillis() - started)
        log.info(
            "account check: connected={} name={} authUser={} error={}",
            status.connected, status.accountName, status.authUser, status.error,
        )
        return status
    }

    /** True when the liked playlist is served (a member) instead of a sign-in prompt. */
    private suspend fun libraryAvailable(cookie: String, authUser: Int): Boolean = try {
        val body = browse(LIKED_BROWSE_ID, continuation = null, cookie = cookie, authUser = authUser)
        // A member gets a playlist page (even an empty one); a guest gets a
        // sign-in prompt, and an unknown/empty answer proves nothing.
        !body.contains("signInEndpoint") &&
            (body.contains("musicPlaylistShelfRenderer") ||
                body.contains("musicResponsiveListItemRenderer") ||
                body.contains("musicShelfRenderer"))
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        false
    }

    /**
     * Account-menu body for [authUser], memoised for one status check: the
     * same request answers both "is this signed in?" and "what is the
     * avatar?", and the fallback path used to fetch it twice.
     */
    private suspend fun accountMenuBody(
        cookie: String,
        authUser: Int,
        memo: MutableMap<Int, String?>,
    ): String? {
        if (memo.containsKey(authUser)) return memo[authUser]
        val body = """{"context":{"client":{"clientName":"WEB_REMIX","clientVersion":"${YTMusicService.clientVersion()}","hl":"en","gl":"US"}}}"""
        val raw = try {
            postJson?.invoke(ACCOUNT_MENU_URL, body, cookie)
                ?: postOnce(ACCOUNT_MENU_URL, body, cookie, authUser)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
        memo[authUser] = raw
        return raw
    }

    /** True when the account menu proves a signed-in session (no sign-in entry). */
    private suspend fun menuIsSignedIn(cookie: String, authUser: Int): Boolean {
        val raw = accountMenuBody(cookie, authUser, HashMap()) ?: return false
        // An empty/unknown answer must never count as signed in.
        return raw.contains("multiPageMenuRenderer") && !raw.contains("signInEndpoint")
    }

    /**
     * The signed-in profile avatar. The account menu carries it as an
     * `accountPhoto` thumbnail; we ask for a watch-sized rendition instead of
     * the default 10 px one.
     */
    private suspend fun accountMenuThumbnail(cookie: String, authUser: Int): String? {
        val raw = accountMenuBody(cookie, authUser, HashMap()) ?: return null
        return findAccountThumbnail(json.parseToJsonElement(raw))
    }

    /** First `accountPhoto` thumbnail (largest rendition) in a menu tree. */
    internal fun findAccountThumbnail(element: kotlinx.serialization.json.JsonElement): String? {
        val obj = (element as? JsonObject)
        if (obj != null) {
            obj.getObject("accountPhoto")?.getArray("thumbnails")
                ?.lastOrNull()?.asObject()?.getString("url")
                ?.takeIf { it.isNotBlank() }
                ?.let { return avatarAtSize(it, 160) }
            for ((key, child) in obj.entries) {
                if (key == "accountPhoto") continue
                findAccountThumbnail(child)?.let { return it }
            }
            return null
        }
        (element as? JsonArray)?.let { arr ->
            for (item in arr) findAccountThumbnail(item)?.let { return it }
        }
        return null
    }

    /** Rewrites a yt3 avatar URL's size suffix (…=s10, …=w120-h120-…) to [px]. */
    internal fun avatarAtSize(url: String, px: Int): String {
        val match = ACC_STREAM_SUFFIX_RE.find(url)
        return if (match != null) url.replaceRange(match.range, "=s$px") else "$url=s$px"
    }

    /** Liked songs, newest first, following continuations up to [limit]. */
    suspend fun likedSongs(limit: Int = 50): List<YtmTrack> =
        playlistTracks(LIKED_BROWSE_ID, limit)

    /**
     * A YouTube Music mix/playlist card from the home feed. [id] is the
     * browse id to open it (`/api/account/mix?id=...`).
     */
    @Serializable
    data class AccountMix(
        val id: String,
        val title: String,
        val subtitle: String? = null,
        val thumbnailUrl: String? = null,
    )

    /**
     * Mix cards for the Mix screen, from YouTube Music's own
     * `FEmusic_mixed_for_you` page - the same "Mix for you" cards (My
     * Supermix, My Mix 1..3, Focus/Chill/Energy…) and collage artwork the YT
     * Music app shows. The home feed is only a fallback: it carries plain
     * song-seeded radios, which is why the screen used to look nothing like
     * the app.
     */
    suspend fun mixes(limit: Int = 10): List<AccountMix> {
        val cookie = YoutubeSession.cookie ?: return emptyList()
        val key = "${YoutubeSession.authUser}:${cookieCacheKey(cookie)}"
        val page = runCatching {
            mixedForYouPages.getOrLoad(key, MIXES_PAGE_TTL_MS) {
                browse(MIXED_FOR_YOU_BROWSE_ID, continuation = null, cookie = cookie)
            }
        }.getOrNull()
        val cards = page?.let { parseMixedForYou(it, limit) }.orEmpty()
        if (cards.isNotEmpty()) return cards
        return mixesFromPage(homePage(cookie), limit)
    }

    /** Pure half of [mixes]: the mixed-for-you grid, without library shortcuts. */
    internal fun parseMixedForYou(body: String, limit: Int): List<AccountMix> {
        if (limit <= 0) return emptyList()
        // One extra: "Liked Music" is a pinned library shortcut, not a mix.
        return parseHomeMixes(body, limit + 1)
            .filterNot { it.id == LIKED_BROWSE_ID }
            .take(limit)
    }

    /** Pure half of [mixes] (unit-tested against recorded fixtures). */
    internal fun mixesFromPage(body: String, limit: Int): List<AccountMix> {
        // Prefer YouTube Music's OWN mix cards ("My Supermix", "Your favorite
        // artists mix", …): they are the real curated queues the YT Music app
        // shows, so Wearsic no longer fabricates one radio per home song (those
        // radios overlap heavily, which read as the same songs repeating).
        val cards = parseHomeMixes(body, limit)
        if (cards.isNotEmpty()) return cards
        // A home feed without mix cards (fresh account): keep the old
        // song-seeded fallback so the screen is never empty.
        return mixesFromHome(body, limit)
    }

    /** Pure half of [mixes] (unit-tested). */
    internal fun mixesFromHome(body: String, limit: Int): List<AccountMix> {
        if (limit <= 0) return emptyList()
        val tracks = parseHomePage(body, limit)
        val seen = HashSet<String>()
        return tracks.mapNotNull { track ->
            if (!seen.add(track.videoId)) return@mapNotNull null
            AccountMix(
                id = "RDAMVM${track.videoId}",
                title = track.title ?: "Mix",
                subtitle = "Mix · " + (track.artist ?: "YouTube Music"),
                thumbnailUrl = track.thumbnailUrl,
            )
        }.take(limit)
    }

    /** A titled home shelf ("Song mixes", "Trending songs for you", …). */
    data class AccountShelf(val title: String, val tracks: List<YtmTrack>)

    /** Titled shelves from the signed-in home feed, in YouTube's order. */
    suspend fun homeShelves(limitShelves: Int = 6, perShelf: Int = 20): List<AccountShelf> {
        val cookie = YoutubeSession.cookie ?: return emptyList()
        return parseHomeShelves(homePage(cookie), limitShelves, perShelf)
    }

    /** Pure shelf parser (unit-tested against recorded fixtures). */
    internal fun parseHomeShelves(body: String, limitShelves: Int, perShelf: Int): List<AccountShelf> {
        if (limitShelves <= 0 || perShelf <= 0) return emptyList()
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        val shelves = mutableListOf<AccountShelf>()
        fun walk(element: kotlinx.serialization.json.JsonElement) {
            if (shelves.size >= limitShelves) return
            when (element) {
                is JsonObject -> {
                    element.getObject("musicCarouselShelfRenderer")?.let { carousel ->
                        val title = firstText(carousel.getObject("header")) ?: "For you"
                        val tracks = mutableListOf<YtmTrack>()
                        val seen = HashSet<String>()
                        carousel.getArray("contents")?.forEach {
                            collectSongRows(it, tracks, perShelf, seen, includeTwoRow = true)
                        }
                        if (tracks.isNotEmpty()) shelves.add(AccountShelf(title, tracks))
                    }
                    for ((key, child) in element.entries) {
                        if (key == "musicCarouselShelfRenderer") continue
                        walk(child)
                    }
                }
                is kotlinx.serialization.json.JsonArray -> element.forEach { walk(it) }
                else -> Unit
            }
        }
        walk(root)
        return shelves
    }

    /** First non-blank `text` value anywhere under [element]. */
    private fun firstText(element: kotlinx.serialization.json.JsonElement?): String? {
        if (element == null) return null
        val obj = (element as? JsonObject)
        if (obj != null) {
            obj["text"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
                ?.takeIf { it.isNotBlank() }?.let { return it }
            for ((key, child) in obj.entries) {
                if (key == "text") continue
                firstText(child)?.let { return it }
            }
            return null
        }
        (element as? JsonArray)?.let { arr ->
            for (item in arr) firstText(item)?.let { return it }
        }
        return null
    }

    /** Tracks of a mix/playlist, following continuations up to [limit]. */
    suspend fun mixTracks(browseId: String, limit: Int = 50): List<YtmTrack> {
        // Browse ids are opaque YouTube tokens; keep them to the URL-safe
        // alphabet so a pasted value can never smuggle another request shape.
        if (!ACC_BROWSE_ID_RE.matches(browseId)) return emptyList()
        return playlistTracks(browseId, limit)
    }

    /** A public playlist/album fetched the lean way (one browse round trip). */
    internal data class LeanPlaylist(
        val browseId: String,
        val name: String?,
        val tracks: List<YtmTrack>,
    )

    /**
     * Lean first step for opening an album/playlist URL: ONE InnerTube
     * browse of the playlist instead of a full NewPipe playlist scrape
     * (seconds of page parsing on the phone CPU). Public playlists answer
     * as a guest; the signed-in cookie rides along when configured.
     * Returns null on any miss — the caller falls back to the extractor.
     */
    internal suspend fun leanPlaylistByUrl(url: String, limit: Int = 50): LeanPlaylist? {
        val listId = parsePlaylistIdFromUrl(url) ?: return null
        val browseId = if (listId.startsWith("VL")) listId else "VL$listId"
        if (!ACC_BROWSE_ID_RE.matches(browseId)) return null
        val body = runCatching { browse(browseId, null, YoutubeSession.cookie) }.getOrNull() ?: return null
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return null
        val pageArt = runCatching { headerThumbnail(root) }.getOrNull()
        // Guest browse responses carry no header renderer at all; the rows'
        // own album column is the title then.
        val name = parsePlaylistTitle(root)
        val pageArtist = runCatching { parseHeaderArtist(root) }.getOrNull()
        val tracks = parseLikedPage(root, limit).map { track ->
            var filled = track
            if (filled.thumbnailUrl == null && pageArt != null) filled = filled.copy(thumbnailUrl = pageArt)
            if (filled.artist.isNullOrBlank() && pageArtist != null) filled = filled.copy(artist = pageArtist)
            if (filled.album.isNullOrBlank() && name != null) filled = filled.copy(album = name)
            filled
        }
        if (tracks.isEmpty()) return null
        return LeanPlaylist(browseId, name ?: tracks.firstOrNull()?.album, tracks)
    }

    /** `list=` query value from a playlist/album/watch URL, when present. */
    internal fun parsePlaylistIdFromUrl(url: String): String? =
        ACC_LIST_PARAM_RE.find(url)?.groupValues?.get(1)

    /** Album/playlist page title from the playlist header renderer, if any. */
    internal fun parsePlaylistTitle(root: JsonElement): String? {
        fun walk(element: JsonElement): String? {
            val obj = element as? JsonObject ?: return null
            // Playlist pages use musicPlaylistHeaderRenderer; album pages
            // answer with musicResponsiveHeaderRenderer or the immersive
            // header the artist pages use.
            for (rendererKey in listOf(
                "musicPlaylistHeaderRenderer",
                "musicResponsiveHeaderRenderer",
                "musicImmersiveHeaderRenderer",
            )) {
                obj.getObject(rendererKey)?.let { header ->
                    val title = header.getObject("title")?.getArray("runs")
                        ?.mapNotNull { it.asObject()?.getString("text") }
                        ?.joinToString("")?.trim()?.takeIf { it.isNotEmpty() }
                    if (title != null) return title
                }
            }
            for ((key, child) in obj.entries) {
                if (key == "musicPlaylistHeaderRenderer" || key == "musicResponsiveHeaderRenderer" ||
                    key == "musicImmersiveHeaderRenderer"
                ) {
                    continue
                }
                runCatching { walk(child) }.getOrNull()?.let { return it }
                (child as? JsonArray)?.let { arr ->
                    for (item in arr) walk(item)?.let { return it }
                }
            }
            return null
        }
        return walk(root)
    }

    /**
     * Artist name from an album/playlist page header. Album track rows
     * carry NO artist column (the artist lives only in the header:
     * strapline/owner/subtitle runs) — without this, album songs reach the
     * watch with a blank artist and render as "Unknown Artist".
     */
    internal fun parseHeaderArtist(root: JsonElement): String? {
        fun runsOf(header: JsonObject, key: String): List<JsonObject> =
            header.getObject(key)?.getArray("runs")?.mapNotNull { it.asObject() }.orEmpty()

        fun artistFromRuns(runs: List<JsonObject>): String? {
            // Prefer the run that links to a channel (UC… browse id): that
            // run's text IS the artist name on album/playlist headers.
            for (run in runs) {
                val browseId = run.getObject("navigationEndpoint")
                    ?.getObject("browseEndpoint")?.getString("browseId")
                if (browseId != null && browseId.startsWith("UC")) {
                    run.getString("text")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
                }
            }
            // Fallback: first segment of the joined runs before " • "
            // ("Arizona Zervas • Album • 2024"), skipping type words.
            val joined = runs.mapNotNull { it.getString("text") }.joinToString("").trim()
            val first = joined.split("•").firstOrNull()?.trim().orEmpty()
            return first.takeIf {
                it.isNotEmpty() && it.lowercase() !in setOf("album", "single", "ep", "playlist", "song") &&
                    it.any { ch -> ch.isLetter() }
            }
        }

        fun walk(element: JsonElement): String? {
            val obj = element as? JsonObject ?: return null
            for (rendererKey in listOf(
                "musicResponsiveHeaderRenderer",
                "musicPlaylistHeaderRenderer",
                "musicImmersiveHeaderRenderer",
            )) {
                obj.getObject(rendererKey)?.let { header ->
                    // Responsive album headers carry the artist in
                    // "straplineTextOne" (verified live); playlists use
                    // "strapline"/"owner"; subtitle is the last resort.
                    for (key in listOf("straplineTextOne", "strapline", "owner", "subtitle")) {
                        artistFromRuns(runsOf(header, key))?.let { return it }
                    }
                }
            }
            for ((key, child) in obj.entries) {
                if (key == "musicResponsiveHeaderRenderer" || key == "musicPlaylistHeaderRenderer" ||
                    key == "musicImmersiveHeaderRenderer"
                ) {
                    continue
                }
                runCatching { walk(child) }.getOrNull()?.let { return it }
                (child as? JsonArray)?.let { arr ->
                    for (item in arr) walk(item)?.let { return it }
                }
            }
            return null
        }
        return walk(root)
    }

    private suspend fun playlistTracks(browseId: String, limit: Int): List<YtmTrack> {
        if (browseId.startsWith("RD")) return radioTracks(browseId, limit)
        val cookie = YoutubeSession.cookie ?: return emptyList()
        val out = mutableListOf<YtmTrack>()
        val seen = HashSet<String>()
        var continuation: String? = null
        var pages = 0
        while (out.size < limit && pages < MAX_PAGES) {
            pages++
            val body = browse(browseId, continuation, cookie)
            // Album/playlist track rows often carry no artwork, artist, or
            // album of their own (all three live in the page header), so
            // every row inherits them instead of showing blanks.
            val root = runCatching { json.parseToJsonElement(body) }.getOrNull()
            val pageArt = root?.let { runCatching { headerThumbnail(it) }.getOrNull() }
            val pageArtist = root?.let { runCatching { parseHeaderArtist(it) }.getOrNull() }
            val pageAlbum = root?.let { runCatching { parsePlaylistTitle(it) }.getOrNull() }
            for (track in parseLikedPage(body, limit - out.size)) {
                if (seen.add(track.videoId)) {
                    var filled = track
                    if (filled.thumbnailUrl == null && pageArt != null) filled = filled.copy(thumbnailUrl = pageArt)
                    if (filled.artist.isNullOrBlank() && pageArtist != null) filled = filled.copy(artist = pageArtist)
                    if (filled.album.isNullOrBlank() && pageAlbum != null) filled = filled.copy(album = pageAlbum)
                    out.add(filled)
                }
            }
            continuation = findContinuationToken(json.parseToJsonElement(body)) ?: break
        }
        return out
    }

    /** Song rows from the signed-in home feed (all shelves, deduped). */
    suspend fun homeFeed(limit: Int = 25): List<YtmTrack> {
        val cookie = YoutubeSession.cookie ?: return emptyList()
        return parseHomePage(homePage(cookie), limit)
    }

    /** Radio/mix queue via the next endpoint (the watched-song radio). */
    private suspend fun radioTracks(playlistId: String, limit: Int): List<YtmTrack> {
        val cookie = YoutubeSession.cookie ?: return emptyList()
        val out = mutableListOf<YtmTrack>()
        val seen = HashSet<String>()
        var continuation: String? = null
        var pages = 0
        while (out.size < limit && pages < MAX_PAGES) {
            pages++
            val context = """{"client":{"clientName":"WEB_REMIX","clientVersion":"${YTMusicService.clientVersion()}","hl":"en","gl":"US"}}"""
            val body = if (continuation == null) {
                """{"context":$context,"enablePersistentPlaylistPanel":true,"isAudioOnly":true,"playlistId":"$playlistId"}"""
            } else {
                val token = continuation.replace("\\", "\\\\").replace("\"", "\\\"")
                """{"context":$context,"continuation":"$token"}"""
            }
            val url = "https://music.youtube.com/youtubei/v1/next?alt=json&key=${YTMusicService.API_KEY}"
            val raw = try {
                postJson?.invoke(url, body, cookie)
                    ?: postOnce(url, body, cookie, YoutubeSession.authUser)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed LATER page must not lose the songs already
                // collected: the mix returns what it has (typically the
                // first ~25) instead of failing whole. A first-page
                // failure still propagates (nothing collected, real error).
                if (out.isEmpty()) throw e
                log.warn(
                    "radio continuation page {} failed after {} songs: {}",
                    pages, out.size, (e.message ?: e.javaClass.simpleName).take(120),
                )
                break
            }
            out += parseRadioTracks(raw, limit - out.size, seen)
            val nextContinuation = runCatching {
                findContinuationToken(json.parseToJsonElement(raw))
            }.getOrNull() ?: break
            // A repeated token would re-fetch the same page until MAX_PAGES.
            if (nextContinuation == continuation) break
            continuation = nextContinuation
        }
        return out
    }

    /** Song rows out of a radio queue (playlistPanelVideoRenderer), pure. */
    internal fun parseRadioTracks(
        body: String,
        limit: Int,
        seen: MutableSet<String> = HashSet(),
    ): List<YtmTrack> {
        if (limit <= 0) return emptyList()
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<YtmTrack>()
        fun walk(element: kotlinx.serialization.json.JsonElement) {
            if (out.size >= limit) return
            when (element) {
                is JsonObject -> {
                    element.getObject("playlistPanelVideoRenderer")?.let { row ->
                        val videoId = row.getString("videoId")
                        val title = row.getObject("title")?.getArray("runs")
                            ?.mapNotNull { it.asObject()?.getString("text") }?.joinToString("")
                            ?.takeIf { it.isNotBlank() }
                        // Byline runs are "Artist • Album • year"-shaped: the
                        // artist is everything before the first bullet run,
                        // the album is the MUSIC_PAGE_TYPE_ALBUM run. Joining
                        // every run leaked " • Album" into the artist name.
                        val bylineRuns = row.getObject("longBylineText")?.getArray("runs")
                            ?.mapNotNull { it.asObject() } ?: emptyList()
                        val artistRuns = bylineRuns.takeWhile {
                            it.getString("text")?.trim() != "•"
                        }
                        val artist = artistRuns.mapNotNull { it.getString("text") }
                            .joinToString("").trim().takeIf { it.isNotBlank() }
                        fun browseIdOf(run: JsonObject): String? = run
                            .getObject("navigationEndpoint")?.getObject("browseEndpoint")
                            ?.getString("browseId")
                        val artistId = artistRuns.firstOrNull { browseIdOf(it)?.startsWith("UC") == true }
                            ?.let { browseIdOf(it) }
                        val album = bylineRuns.firstOrNull { run ->
                            run.getObject("navigationEndpoint")?.getObject("browseEndpoint")
                                ?.getObject("browseEndpointContextSupportedConfigs")
                                ?.getObject("browseEndpointContextMusicConfig")
                                ?.getString("pageType") == "MUSIC_PAGE_TYPE_ALBUM"
                        }?.getString("text")?.takeIf { albumText ->
                            albumText.isNotBlank() &&
                                (title == null || albumText.trim().lowercase() != title.trim().lowercase())
                        }
                        val duration = (row.getObject("lengthText")?.getString("simpleText")
                            ?: row.getObject("lengthText")?.getArray("runs")?.firstOrNull()
                                ?.asObject()?.getString("text"))
                            ?.let { parseDurationToMs(it) }
                        val thumb = row.getObject("thumbnail")?.getArray("thumbnails")
                            ?.mapNotNull { el ->
                                val o = (el as? JsonObject) ?: return@mapNotNull null
                                val url = o["url"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
                                    ?: return@mapNotNull null
                                (o["width"]?.let { runCatching { it.jsonPrimitive.content.toInt() }.getOrNull() } ?: 0) to url
                            }?.maxByOrNull { it.first }?.second
                        // Radio queues happily repeat a song from a different
                        // upload (official audio vs video), so a videoId-only
                        // dedupe left visible duplicates in a mix. The same
                        // title by the same artist is the same song here.
                        val songKey = title?.let { t ->
                            "${t.lowercase().trim()}|${artist.orEmpty().lowercase().trim()}"
                        }
                        if (!videoId.isNullOrBlank() && songKey != null &&
                            seen.add(videoId) && seen.add(songKey)
                        ) {
                            out.add(
                                YtmTrack(
                                    videoId = videoId, title = title, artist = artist,
                                    durationMs = duration, thumbnailUrl = thumb,
                                    album = album, artistId = artistId,
                                ),
                            )
                        }
                    }
                    for ((key, child) in element.entries) {
                        if (key == "playlistPanelVideoRenderer") continue
                        walk(child)
                    }
                }
                is kotlinx.serialization.json.JsonArray -> element.forEach { walk(it) }
                else -> Unit
            }
        }
        walk(root)
        return out
    }

    // ------------------------------------------------------------------
    // Writes (two-way sync)
    // ------------------------------------------------------------------

    /** YouTube's endpoint for a rating (LIKE / DISLIKE / INDIFFERENT). */
    internal fun likeEndpoint(rating: String): String = when (rating.trim().uppercase()) {
        "LIKE" -> "like/like"
        "DISLIKE" -> "like/dislike"
        else -> "like/removelike"
    }

    /**
     * Rates a song on the account (the same thumbs YouTube Music shows).
     * Returns true when YouTube accepted it. The caller keeps its optimistic
     * UI honest by rolling back on false.
     */
    suspend fun rate(videoId: String, rating: String): Boolean {
        if (!ACC_VIDEO_ID_RE.matches(videoId)) return false
        val cookie = YoutubeSession.cookie ?: return false
        val body = """{"context":{"client":{"clientName":"WEB_REMIX","clientVersion":"${YTMusicService.clientVersion()}","hl":"en","gl":"US"}},"target":{"videoId":"$videoId"}}"""
        return try {
            postOnce(
                "https://music.youtube.com/youtubei/v1/${likeEndpoint(rating)}",
                body, cookie, YoutubeSession.authUser,
            )
            log.info("rated {} as {}", videoId, rating.uppercase())
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            log.warn("rating {} failed: {}", videoId, (e.message ?: e.javaClass.simpleName).take(120))
            false
        }
    }

    // ---- Playlists: listing + edits ------------------------------------

    /** One playlist from the account's YouTube Music library. */
    data class AccountPlaylist(
        val id: String,
        val title: String,
        val subtitle: String? = null,
        val thumbnailUrl: String? = null,
    )

    /** The account's own playlists (library "Playlists" shelf). */
    suspend fun playlists(limit: Int = 25): List<AccountPlaylist> {
        val cookie = YoutubeSession.cookie ?: return emptyList()
        val body = browse(PLAYLISTS_BROWSE_ID, continuation = null, cookie = cookie)
        return parseAccountPlaylists(body, limit)
    }

    /** YouTube's tailored playlist recommendations from the home feed. */
    suspend fun recommendedPlaylists(limit: Int = 10): List<AccountPlaylist> {
        val cookie = YoutubeSession.cookie ?: return emptyList()
        val body = browse(HOME_BROWSE_ID, continuation = null, cookie = cookie)
        return parseAccountPlaylists(body, limit)
    }

    /** One artist from the account's YouTube Music library. */
    data class AccountArtist(
        val id: String,
        val name: String,
        val subtitle: String? = null,
        val thumbnailUrl: String? = null,
    )

    /**
     * Artists for the account: the saved/subscribed ones first, then the
     * artists YouTube recommends on the home feed when the library has none
     * (a fresh account subscribes to nobody but still gets real catalogs).
     */
    suspend fun artists(limit: Int = 25): List<AccountArtist> {
        val cookie = YoutubeSession.cookie ?: return emptyList()
        val saved = parseAccountArtists(
            browse(ARTISTS_BROWSE_ID, continuation = null, cookie = cookie), limit
        )
        if (saved.size >= limit) return saved
        val seen = saved.mapTo(HashSet()) { it.id }
        val recommended = runCatching {
            parseAccountArtists(
                browse(HOME_BROWSE_ID, continuation = null, cookie = cookie),
                limit - saved.size
            )
        }.getOrDefault(emptyList())
        return saved + recommended.filter { seen.add(it.id) }
    }

    /** Artist page header: portrait, name and a short descriptor. */
    data class ArtistHeader(
        val name: String?,
        val subtitle: String?,
        val thumbnailUrl: String?,
    )

    /** A real artist catalog: portrait + every song YouTube lists for them. */
    data class AccountArtistDetail(
        val id: String,
        val name: String,
        val subtitle: String?,
        val thumbnailUrl: String?,
        val tracks: List<YtmTrack>,
        val albums: List<AccountMix> = emptyList(),
    )

    /**
     * The artist's full YouTube Music catalog (the real page, not the local
     * download grouping): header portrait plus every song across their
     * shelves, deduped and paged through the continuation tokens.
     */
    /**
     * Fills the gaps of an already-collected track from a later parse of the
     * same video. Artist pages need this: the "Top songs" shelf rows carry
     * no duration (and no fixed column), while the full top-songs playlist
     * rows for the same songs do — first-wins `putIfAbsent` kept the shelf's
     * empty duration forever.
     */
    internal fun mergeTrack(existing: YtmTrack, incoming: YtmTrack): YtmTrack = existing.copy(
        title = existing.title ?: incoming.title,
        artist = existing.artist ?: incoming.artist,
        durationMs = existing.durationMs?.takeIf { it > 0 } ?: incoming.durationMs,
        thumbnailUrl = existing.thumbnailUrl ?: incoming.thumbnailUrl,
        album = existing.album ?: incoming.album,
        artistId = existing.artistId ?: incoming.artistId,
    )

    /**
     * Browse + parse the artist's full top-songs playlist. Runs inside the
     * caller's async job so the (multi-MB) parse overlaps the artist page's
     * own tree walks instead of serialising after them. Any failure is an
     * empty list: the shelf rows already parsed still stand.
     */
    private suspend fun fetchTopSongsTracks(
        browseId: String,
        cookie: String?,
        limit: Int,
    ): List<YtmTrack> {
        val startedTop = System.currentTimeMillis()
        val result = try {
            val body = browse(browseId, continuation = null, cookie = cookie)
            val root = runCatching { json.parseToJsonElement(body) }.getOrNull()
            if (root == null) emptyList() else parseLikedPage(root, limit)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            emptyList()
        }
        LatencyMetrics.record("artist.topsongs", System.currentTimeMillis() - startedTop)
        return result
    }

    private fun putMerged(out: MutableMap<String, YtmTrack>, track: YtmTrack) {
        val existing = out[track.videoId]
        out[track.videoId] = if (existing == null) track else mergeTrack(existing, track)
    }

    suspend fun artistPage(channelId: String, limit: Int = 100): AccountArtistDetail? {
        if (!ACC_BROWSE_ID_RE.matches(channelId)) return null
        val cookie = YoutubeSession.cookie ?: return null
        val out = LinkedHashMap<String, YtmTrack>()
        val albums = LinkedHashMap<String, AccountMix>()
        var header: ArtistHeader? = null
        var continuation: String? = null
        var pages = 0
        var topSongsTracks: List<YtmTrack> = emptyList()
        // Continuation pages depend on the previous page's token, but the
        // full top-songs playlist depends ONLY on page 1: fetch it in
        // parallel with the remaining pages instead of after them.
        coroutineScope {
            var topSongsJob: Deferred<List<YtmTrack>>? = null
            while (pages < MAX_PAGES && (out.size < limit || pages <= 1)) {
                pages++
                val started = System.currentTimeMillis()
                val body = browse(channelId, continuation, cookie)
                // Launch the top-songs fetch from the RAW body before the
                // multi-MB JSON parse: the shelf id sits in the title run /
                // bottom endpoint near "Top songs", which a bounded raw
                // scan finds in milliseconds. The network round trip then
                // overlaps the parse and every tree walk below instead of
                // starting after them (measured ~0.2-0.3s on this CPU).
                if (pages == 1) {
                    parseTopSongsPlaylistIdRaw(body)?.let { id ->
                        topSongsJob = async { fetchTopSongsTracks(id, cookie, limit) }
                    }
                }
                val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: break
                LatencyMetrics.record(
                    if (pages == 1) "artist.page1" else "artist.continuation",
                    System.currentTimeMillis() - started,
                )
                // Raw scan missed (layout change): fall back to the parsed
                // shelf, still BEFORE the expensive tree walks below so its
                // network time overlaps them.
                if (pages == 1 && topSongsJob == null) {
                    parseTopSongsPlaylistId(root)?.let { id ->
                        topSongsJob = async { fetchTopSongsTracks(id, cookie, limit) }
                    }
                }
                if (header == null) header = parseArtistHeader(root)
                val before = out.size
                if (out.size < limit) {
                    // Parsed ONCE above: every extractor below walks the same tree.
                    for (track in parseLikedPage(root, limit - out.size)) putMerged(out, track)
                }
                // Albums and singles live in the carousels: collect them on every
                // page even after the song limit is reached.
                for (album in parseArtistAlbums(root, 60)) albums.putIfAbsent(album.id, album)
                if (out.size == before && pages > 1) break
                continuation = findContinuationToken(root) ?: break
            }
            // The top-songs job parses its own page, so by the time the loop
            // ends only the merge is left on the critical path.
            topSongsTracks = topSongsJob?.await().orEmpty()
        }
        for (track in topSongsTracks) {
            // New tracks stop at the limit; duplicates still merge (that is
            // where the shelf rows gain their durations).
            if (track.videoId !in out && out.size >= limit) continue
            putMerged(out, track)
        }
        if (out.isEmpty() && header?.name == null && albums.isEmpty()) return null
        return AccountArtistDetail(
            id = channelId,
            name = header?.name ?: "Artist",
            subtitle = header?.subtitle,
            thumbnailUrl = header?.thumbnailUrl,
            tracks = out.values.toList(),
            albums = albums.values.toList(),
        )
    }

    /**
     * Albums and singles from an artist page: `MPREb…` two-row cards. The
     * subtitle keeps YouTube's year/type line ("Album · 2023").
     *
     * Only album-ish carousels ("Albums", "Singles & EPs", …) are trusted:
     * the same page also carries "Featured on", "Playlists by …" and "Fans
     * might also like" shelves whose cards belong to OTHER artists. Collecting
     * those made the artist's discography look like random playlists.
     */
    internal fun parseArtistAlbums(body: String, limit: Int): List<AccountMix> {
        if (limit <= 0) return emptyList()
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        return parseArtistAlbums(root, limit)
    }

    /** Element overload: see [parseLikedPage]. */
    internal fun parseArtistAlbums(
        root: kotlinx.serialization.json.JsonElement,
        limit: Int,
    ): List<AccountMix> {
        if (limit <= 0) return emptyList()
        val out = mutableListOf<AccountMix>()
        val seen = HashSet<String>()
        fun collect(element: kotlinx.serialization.json.JsonElement) {
            if (out.size >= limit) return
            val obj = (element as? JsonObject) ?: return
            obj.getObject("musicTwoRowItemRenderer")?.let { renderer ->
                val browseId = renderer.getObject("navigationEndpoint")
                    ?.getObject("browseEndpoint")?.getString("browseId")
                if (browseId != null && browseId.startsWith("MPREb_") && seen.add(browseId)) {
                    val title = renderer.getObject("title")?.getArray("runs")
                        ?.mapNotNull { it.asObject()?.getString("text") }
                        ?.joinToString("")?.trim()?.takeIf { it.isNotEmpty() }
                    val subtitle = renderer.getObject("subtitle")?.getArray("runs")
                        ?.mapNotNull { it.asObject()?.getString("text") }
                        ?.filter { it.trim() != "•" && it.isNotBlank() }
                        ?.joinToString(" · ")?.takeIf { it.isNotEmpty() }
                    if (title != null) {
                        out.add(AccountMix(browseId, title, subtitle, thumbnail(renderer)))
                    }
                }
            }
            for ((key, child) in obj.entries) {
                if (out.size >= limit) break
                if (key == "musicTwoRowItemRenderer") continue
                runCatching {
                    for (item in child.jsonArray) collect(item)
                }.getOrNull() ?: runCatching { collect(child) }
            }
        }

        val albumShelf = ACC_ALBUM_NOISE_RE
        fun walkShelves(element: kotlinx.serialization.json.JsonElement) {
            if (out.size >= limit) return
            val obj = (element as? JsonObject) ?: return
            obj.getObject("musicCarouselShelfRenderer")?.let { shelf ->
                val title = shelf.getObject("header")
                    ?.getObject("musicCarouselShelfBasicHeaderRenderer")
                    ?.getObject("title")?.getArray("runs")
                    ?.mapNotNull { it.asObject()?.getString("text") }
                    ?.joinToString("")?.trim().orEmpty()
                if (albumShelf.containsMatchIn(title)) collect(shelf)
                return
            }
            for ((key, child) in obj.entries) {
                if (out.size >= limit) break
                if (key == "musicCarouselShelfRenderer") continue
                runCatching {
                    for (item in child.jsonArray) walkShelves(item)
                }.getOrNull() ?: runCatching { walkShelves(child) }
            }
        }
        walkShelves(root)
        // Layouts without titled carousels keep the old whole-page scan.
        if (out.isEmpty()) collect(root)
        return out
    }

    /** Browse id of the artist's full top-songs playlist ("Top songs" shelf). */
    internal fun parseTopSongsPlaylistId(body: String): String? {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return null
        return parseTopSongsPlaylistId(root)
    }

    /** Element overload: see [parseLikedPage]. */
    internal fun parseTopSongsPlaylistId(root: kotlinx.serialization.json.JsonElement): String? {
        fun find(element: kotlinx.serialization.json.JsonElement): String? {
            val obj = (element as? JsonObject)
            if (obj != null) {
                obj.getObject("musicShelfRenderer")?.let { shelf ->
                    val title = shelf.getObject("title")?.getArray("runs")
                        ?.mapNotNull { it.asObject()?.getString("text") }
                        ?.joinToString("")?.trim().orEmpty()
                    if (title.equals("Top songs", ignoreCase = true)) {
                        val id = shelf.getObject("bottomEndpoint")
                            ?.getObject("browseEndpoint")?.getString("browseId")
                        if (id != null && id.startsWith("VL")) return id
                    }
                }
                for ((key, child) in obj.entries) {
                    if (key == "musicShelfRenderer") continue
                    find(child)?.let { return it }
                }
                return null
            }
            (element as? JsonArray)?.let { arr ->
                for (item in arr) find(item)?.let { return it }
            }
            return null
        }
        return find(root)
    }

    /**
     * Raw-body pre-scan for the Top songs playlist id: the first `VL…`
     * browseId within a short window after the "Top songs" shelf title
     * (its title run endpoint, or the shelf's bottom endpoint — both name
     * the same playlist). Radio mixes (`VLRD…`) are rejected. Returns null
     * when the window holds no candidate; the caller then falls back to
     * [parseTopSongsPlaylistId] on the parsed tree.
     */
    internal fun parseTopSongsPlaylistIdRaw(body: String): String? {
        val marker = "\"Top songs\""
        val idx = body.indexOf(marker)
        if (idx < 0) return null
        val window = body.substring(idx, minOf(body.length, idx + 1500))
        val id = ACC_VL_BROWSE_ID_RE
            .find(window)?.groupValues?.get(1) ?: return null
        return id.takeIf { !it.startsWith("VLRD") }
    }

    /** Channel ids are `UC` + 22 URL-safe chars; anything else is a name. */
    internal fun looksLikeChannelId(value: String): Boolean =
        ACC_CHANNEL_ID_RE.matches(value)

    /**
     * Artist channel candidates in a YouTube Music search page, best first:
     * exact name matches on artist-typed cards, then any artist-typed card,
     * then any channel.
     */
    internal fun parseArtistBrowseIds(body: String, name: String): List<String> {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        val topResult = mutableListOf<String>()
        val exact = mutableListOf<String>()
        val artistTyped = mutableListOf<String>()
        val anyChannel = mutableListOf<String>()
        fun walk(element: kotlinx.serialization.json.JsonElement) {
            val obj = (element as? JsonObject) ?: return
            // The "Top result" card is the strongest signal: YouTube puts the
            // exact artist there (its id appears nowhere else as a renderer).
            obj.getObject("musicCardShelfRenderer")?.let { renderer ->
                val id = renderer.getObject("onTap")?.getObject("browseEndpoint")?.getString("browseId")
                if (id != null && id.startsWith("UC")) topResult.add(id)
            }
            for (rendererKey in listOf("musicResponsiveListItemRenderer", "musicTwoRowItemRenderer")) {
                obj.getObject(rendererKey)?.let { renderer ->
                    val title = renderer.getObject("title")?.let { title ->
                        title.getArray("runs")?.mapNotNull { it.asObject()?.getString("text") }?.joinToString("")
                    } ?: renderer.getArray("flexColumns")?.firstOrNull()?.asObject()
                        ?.getObject("musicResponsiveListItemFlexColumnRenderer")
                        ?.getObject("text")?.getArray("runs")
                        ?.mapNotNull { it.asObject()?.getString("text") }?.joinToString("")
                    val browse = renderer.getObject("navigationEndpoint")
                        ?.getObject("browseEndpoint")
                    val id = browse?.getString("browseId")
                    if (id != null && id.startsWith("UC")) {
                        val pageType = browse.getObject("browseEndpointContextSupportedConfigs")
                            ?.getObject("browseEndpointContextMusicConfig")
                            ?.getString("pageType")
                        anyChannel.add(id)
                        if (pageType == "MUSIC_PAGE_TYPE_ARTIST") {
                            artistTyped.add(id)
                            // A lookalike channel can share the name; only an
                            // artist-typed exact match is trusted as best.
                            if (title?.trim()?.equals(name.trim(), ignoreCase = true) == true) exact.add(id)
                        }
                    }
                }
            }
            for ((key, child) in obj.entries) {
                if (key in setOf("musicResponsiveListItemRenderer", "musicTwoRowItemRenderer")) continue
                runCatching {
                    for (item in child.jsonArray) walk(item)
                }.getOrNull() ?: runCatching { walk(child) }
            }
        }
        walk(root)
        return (topResult + exact + artistTyped + anyChannel).distinct()
    }

    /** First artist channel in a search page (kept for callers and tests). */
    internal fun parseArtistBrowseId(body: String, name: String): String? =
        parseArtistBrowseIds(body, name).firstOrNull()

    /** Resolves a channel id OR an artist name to a real catalog. */
    suspend fun artistPageByRef(ref: String, limit: Int = 100): AccountArtistDetail? {
        val trimmed = ref.trim()
        if (trimmed.isEmpty()) return null
        if (looksLikeChannelId(trimmed)) return artistPage(trimmed, limit)
        val candidates = searchArtistIds(trimmed)
        if (candidates.isEmpty()) return null
        // Search can surface same-named topic/user channels first, so up to
        // three candidates may be tried. The FIRST candidate is fetched
        // alone: it is the search's best answer (Top-result / exact artist
        // card), and fetching two decoys alongside it tripled the JSON
        // parsing on this phone CPU — measured slower than the first page
        // alone. Only when the first yields no portrait and no songs do the
        // remaining candidates race in parallel. Search order still decides
        // quality; if none qualify, the first candidate's page stands.
        return firstQualifyingArtistPage(candidates) { artistPage(it, limit) }
    }

    /**
     * First candidate (in list order) whose page has songs or a portrait.
     * The first candidate runs alone; the rest (up to two more) run in
     * parallel only if the first does not qualify. Fetch failures count as
     * "does not qualify"; cancellation always propagates.
     */
    internal suspend fun firstQualifyingArtistPage(
        candidates: List<String>,
        fetch: suspend (String) -> AccountArtistDetail?,
    ): AccountArtistDetail? {
        if (candidates.isEmpty()) return null
        fun qualifies(page: AccountArtistDetail?): Boolean =
            page != null && (page.tracks.isNotEmpty() || page.thumbnailUrl != null)
        suspend fun safeFetch(id: String): AccountArtistDetail? = try {
            fetch(id)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val first = safeFetch(candidates.first())
        if (qualifies(first)) return first
        val rest = coroutineScope {
            candidates.drop(1).take(2).map { candidate ->
                async { safeFetch(candidate) }
            }.map { it.await() }
        }
        return rest.firstOrNull { qualifies(it) } ?: first
    }

    /** Searches YouTube Music for an artist name and returns channel ids, best first. */
    suspend fun searchArtistIds(name: String): List<String> {
        val cookie = YoutubeSession.cookie ?: return emptyList()
        val query = name.trim().take(80)
        if (query.isEmpty()) return emptyList()
        // Name → channel ids rarely changes: reuse for a few minutes so a
        // re-open that missed the page cache does not re-pay the search.
        val cacheKey = "${YoutubeSession.authUser}:${cookieCacheKey(cookie)}:${query.lowercase()}"
        artistResolveCache.get(cacheKey)?.let { (cachedAt, ids) ->
            if (ids.isNotEmpty() && now() - cachedAt < ARTIST_RESOLVE_TTL_MS) return ids
        }
        // A recent search row for this artist already carried the channel
        // link: trust it over a fresh resolution round trip (~1s saved).
        artistChannelHint?.invoke(query)?.takeIf { looksLikeChannelId(it) }?.let { hinted ->
            val ids = listOf(hinted)
            artistResolveCache.put(cacheKey, now() to ids)
            log.info("artist resolve: '{}' -> {} (search-row hint)", query, ids)
            return ids
        }
        // JsonPrimitive quotes and escapes the name (KR$NA, AC/DC, …) so a
        // symbol never turns into a different artist.
        val quoted = kotlinx.serialization.json.JsonPrimitive(query).toString()
        suspend fun fetch(params: String?): List<String> {
            val paramsField = params?.let { ",\"params\":\"$it\"" } ?: ""
            val body = """{"context":{"client":{"clientName":"WEB_REMIX","clientVersion":"${YTMusicService.clientVersion()}","hl":"en","gl":"US"}},"query":$quoted$paramsField}"""
            val url = "https://music.youtube.com/youtubei/v1/search?alt=json&key=${YTMusicService.API_KEY}"
            val resp = postJson?.invoke(url, body, cookie)
                ?: postOnce(url, body, cookie, YoutubeSession.authUser)
            return parseArtistBrowseIds(resp, query)
        }
        // The ARTISTS-filtered shelf first: ~4x smaller page and candidates
        // in relevance order. The general search (with its Top-result card)
        // stays as the fallback for names the filtered shelf misses.
        val resolved = fetch(YTMusicService.ARTISTS_PARAMS).ifEmpty { fetch(null) }
        log.info("artist resolve: '{}' -> {}", query, resolved.take(3))
        if (resolved.isNotEmpty()) artistResolveCache.put(cacheKey, now() to resolved)
        return resolved
    }

    /** Pure half of [artistPage]'s header (unit-tested). */
    internal fun parseArtistHeader(element: kotlinx.serialization.json.JsonElement): ArtistHeader? {
        val obj = (element as? JsonObject) ?: return null
        for (key in listOf("musicImmersiveHeaderRenderer", "musicVisualHeaderRenderer")) {
            obj.getObject(key)?.let { renderer ->
                val name = renderer.getObject("title")?.getArray("runs")
                    ?.mapNotNull { it.asObject()?.getString("text") }
                    ?.joinToString("")?.trim()?.takeIf { it.isNotEmpty() }
                val subtitle = renderer.getObject("description")?.getArray("runs")
                    ?.mapNotNull { it.asObject()?.getString("text") }
                    ?.joinToString("")?.trim()?.takeIf { it.isNotEmpty() }
                val thumb = thumbnail(renderer)
                if (name != null || thumb != null) return ArtistHeader(name, subtitle, thumb)
            }
        }
        for ((key, child) in obj.entries) {
            if (key in setOf("musicImmersiveHeaderRenderer", "musicVisualHeaderRenderer")) continue
            runCatching {
                for (item in child.jsonArray) parseArtistHeader(item)?.let { return it }
            }.getOrNull() ?: runCatching { parseArtistHeader(child)?.let { return it } }
        }
        return null
    }

    /** Pure half of [artists] (unit-tested): `UC…` channel cards only. */
    internal fun parseAccountArtists(body: String, limit: Int): List<AccountArtist> {
        if (limit <= 0) return emptyList()
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<AccountArtist>()
        val seen = HashSet<String>()
        fun walk(element: kotlinx.serialization.json.JsonElement) {
            if (out.size >= limit) return
            val obj = (element as? JsonObject) ?: return
            obj.getObject("musicTwoRowItemRenderer")?.let { renderer ->
                val browseId = renderer.getObject("navigationEndpoint")
                    ?.getObject("browseEndpoint")?.getString("browseId")
                if (browseId != null && browseId.startsWith("UC") && seen.add(browseId)) {
                    val name = renderer.getObject("title")?.getArray("runs")
                        ?.mapNotNull { it.asObject()?.getString("text") }
                        ?.joinToString("")?.trim()?.takeIf { it.isNotEmpty() }
                    val subtitle = renderer.getObject("subtitle")?.getArray("runs")
                        ?.mapNotNull { it.asObject()?.getString("text") }
                        ?.filter { it.trim() != "•" && it.isNotBlank() }
                        ?.joinToString(" · ")?.takeIf { it.isNotEmpty() }
                    if (name != null) {
                        out.add(AccountArtist(browseId, name, subtitle, thumbnail(renderer)))
                    }
                }
            }
            for ((key, child) in obj.entries) {
                if (out.size >= limit) break
                if (key == "musicTwoRowItemRenderer") continue
                runCatching {
                    for (item in child.jsonArray) walk(item)
                }.getOrNull() ?: runCatching { walk(child) }
            }
        }
        walk(root)
        return out
    }

    /** Pure half of [playlists] (unit-tested): only real `VL…` playlist cards. */
    internal fun parseAccountPlaylists(body: String, limit: Int): List<AccountPlaylist> {
        if (limit <= 0) return emptyList()
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<AccountPlaylist>()
        val seen = HashSet<String>()
        fun walk(element: kotlinx.serialization.json.JsonElement) {
            if (out.size >= limit) return
            val obj = (element as? JsonObject) ?: return
            obj.getObject("musicTwoRowItemRenderer")?.let { renderer ->
                val browseId = renderer.getObject("navigationEndpoint")
                    ?.getObject("browseEndpoint")?.getString("browseId")
                if (browseId != null && browseId.startsWith("VL") && seen.add(browseId)) {
                    val title = renderer.getObject("title")?.getArray("runs")
                        ?.mapNotNull { it.asObject()?.getString("text") }
                        ?.joinToString("")?.trim()?.takeIf { it.isNotEmpty() }
                    val subtitle = renderer.getObject("subtitle")?.getArray("runs")
                        ?.mapNotNull { it.asObject()?.getString("text") }
                        ?.filter { it.trim() != "•" && it.isNotBlank() }
                        ?.joinToString(" · ")?.takeIf { it.isNotEmpty() }
                    if (title != null) {
                        out.add(AccountPlaylist(browseId, title, subtitle, thumbnail(renderer)))
                    }
                }
            }
            for ((key, child) in obj.entries) {
                if (out.size >= limit) break
                if (key == "musicTwoRowItemRenderer") continue
                runCatching {
                    for (item in child.jsonArray) walk(item)
                }.getOrNull() ?: runCatching { walk(child) }
            }
        }
        walk(root)
        return out
    }

    /**
     * setVideoId per song on a playlist page. YouTube requires it to REMOVE
     * an item; it is stable until the playlist changes.
     */
    internal fun parsePlaylistSetVideoIds(body: String): Map<String, String> {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyMap()
        val out = HashMap<String, String>()
        fun walk(element: kotlinx.serialization.json.JsonElement) {
            val obj = (element as? JsonObject) ?: return
            obj.getObject("playlistItemData")?.let { data ->
                val videoId = data.getString("videoId")
                val setVideoId = data.getString("playlistSetVideoId") ?: data.getString("setVideoId")
                if (videoId != null && setVideoId != null) out[videoId] = setVideoId
            }
            for ((key, child) in obj.entries) {
                if (key == "playlistItemData") continue
                runCatching {
                    for (item in child.jsonArray) walk(item)
                }.getOrNull() ?: runCatching { walk(child) }
            }
        }
        walk(root)
        return out
    }

    /** The Liked Songs list is the like feed, not an editable playlist. */
    internal fun isLikedPlaylist(playlistId: String): Boolean =
        playlistId == "LM" || playlistId == LIKED_BROWSE_ID || playlistId == "account:liked"

    /** A transient upstream answer worth retrying (never a bad cookie's 401/403). */
    internal fun shouldRetryUpstream(status: Int): Boolean =
        status == 408 || status == 429 || status in 500..599

    /** Short exponential backoff with jitter: 400ms, 800ms, 1.6s (+0-250ms). */
    internal fun upstreamBackoffMs(attempt: Int): Long {
        val exp = 400L shl (attempt - 1).coerceIn(0, 5)
        return exp + kotlin.random.Random.nextLong(0, 250)
    }

    /** Raw edit_playlist playlist id: browse ids carry a `VL` prefix. */
    internal fun editablePlaylistId(playlistId: String): String =
        playlistId.removePrefix("account:playlist:").removePrefix("VL")

    /** One `browse/edit_playlist` action. */
    internal fun playlistActionJson(action: String, videoId: String, setVideoId: String? = null): String =
        if (action == "ADD_VIDEO") {
            """{"action":"ADD_VIDEO","addedVideoId":"$videoId"}"""
        } else {
            """{"action":"REMOVE_VIDEO","removedVideoId":"$videoId","setVideoId":"${setVideoId.orEmpty()}"}"""
        }

    internal fun editPlaylistBody(playlistId: String, actions: List<String>): String =
        """{"context":{"client":{"clientName":"WEB_REMIX","clientVersion":"${YTMusicService.clientVersion()}","hl":"en","gl":"US"}},"playlistId":"$playlistId","actions":[${actions.joinToString(",")}]}"""

    private suspend fun playlistSetVideoIds(playlistId: String): Map<String, String> {
        val cookie = YoutubeSession.cookie ?: return emptyMap()
        val browseId = if (playlistId.startsWith("VL")) playlistId else "VL$playlistId"
        val out = HashMap<String, String>()
        var continuation: String? = null
        var pages = 0
        while (pages < MAX_PAGES) {
            pages++
            val body = browse(browseId, continuation, cookie)
            out.putAll(parsePlaylistSetVideoIds(body))
            continuation = findContinuationToken(json.parseToJsonElement(body)) ?: break
        }
        return out
    }

    /**
     * Adds/removes songs on an account playlist. The liked-songs reference
     * maps to the like feed (add = LIKE, remove = INDIFFERENT). Returns true
     * only when YouTube accepted every action.
     */
    suspend fun editPlaylist(playlistId: String, add: List<String>, remove: List<String>): Boolean {
        val cookie = YoutubeSession.cookie ?: return false
        val cleanAdd = add.filter { ACC_VIDEO_ID_RE.matches(it) }.distinct()
        val cleanRemove = remove.filter { ACC_VIDEO_ID_RE.matches(it) }.distinct()
        if (cleanAdd.isEmpty() && cleanRemove.isEmpty()) return false
        if (isLikedPlaylist(playlistId)) {
            var ok = true
            for (videoId in cleanAdd) ok = rate(videoId, "LIKE") && ok
            for (videoId in cleanRemove) ok = rate(videoId, "INDIFFERENT") && ok
            return ok
        }
        val rawId = editablePlaylistId(playlistId)
        if (!ACC_BROWSE_ID_RE.matches(rawId)) return false
        val setIds = if (cleanRemove.isEmpty()) emptyMap() else playlistSetVideoIds(rawId)
        val actions = buildList {
            cleanAdd.forEach { add(playlistActionJson("ADD_VIDEO", it)) }
            cleanRemove.forEach { videoId ->
                setIds[videoId]?.let { add(playlistActionJson("REMOVE_VIDEO", videoId, it)) }
            }
        }
        if (actions.isEmpty()) return false
        return try {
            postOnce(
                "https://music.youtube.com/youtubei/v1/browse/edit_playlist?alt=json&key=${YTMusicService.API_KEY}",
                editPlaylistBody(rawId, actions), cookie, YoutubeSession.authUser,
            )
            log.info("playlist {} edited: +{} -{}", rawId, cleanAdd.size, cleanRemove.size)
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            log.warn("playlist edit {} failed: {}", rawId, (e.message ?: e.javaClass.simpleName).take(120))
            false
        }
    }

    // ---- Library (save / remove) ---------------------------------------

    internal fun libraryEndpoint(action: String, type: String): String = when (type) {
        "artist" -> if (action == "add") "subscription/subscribe" else "subscription/unsubscribe"
        else -> if (action == "add") "like/like" else "like/removelike"
    }

    internal fun libraryBody(action: String, type: String, id: String): String {
        val target = when (type) {
            "artist" -> """"channelIds":["$id"]"""
            "playlist" -> """"target":{"playlistId":"$id"}"""
            "album" -> """"target":{"browseId":"$id"}"""
            else -> """"target":{"videoId":"$id"}"""
        }
        return """{"context":{"client":{"clientName":"WEB_REMIX","clientVersion":"${YTMusicService.clientVersion()}","hl":"en","gl":"US"}},$target}"""
    }

    /**
     * Saves/removes an item in the YouTube Music library: a song (the like
     * feed), a playlist/album, or an artist subscription.
     */
    suspend fun library(action: String, type: String, id: String): Boolean {
        val add = action.trim().lowercase() != "remove"
        val kind = type.trim().lowercase()
        if (kind !in setOf("song", "album", "playlist", "artist")) return false
        if (kind == "song") return rate(id, if (add) "LIKE" else "INDIFFERENT")
        if (!ACC_BROWSE_ID_RE.matches(id)) return false
        val cookie = YoutubeSession.cookie ?: return false
        return try {
            postOnce(
                "https://music.youtube.com/youtubei/v1/${libraryEndpoint(if (add) "add" else "remove", kind)}",
                libraryBody(if (add) "add" else "remove", kind, id), cookie, YoutubeSession.authUser,
            )
            log.info("library {} {} {}", if (add) "saved" else "removed", kind, id)
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            log.warn("library {} {} failed: {}", kind, id, (e.message ?: e.javaClass.simpleName).take(120))
            false
        }
    }

    // ------------------------------------------------------------------
    // Parsing (pure, unit-tested)
    // ------------------------------------------------------------------

    internal fun parseLikedPage(body: String, limit: Int): List<YtmTrack> {
        if (limit <= 0) return emptyList()
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        return parseLikedPage(root, limit)
    }

    /**
     * Element overload: a caller that already parsed the page (for the header,
     * albums or the continuation token) must not parse the same multi-megabyte
     * body again for every extractor.
     */
    internal fun parseLikedPage(root: kotlinx.serialization.json.JsonElement, limit: Int): List<YtmTrack> {
        if (limit <= 0) return emptyList()
        val out = mutableListOf<YtmTrack>()
        val seen = HashSet<String>()
        collectSongRows(root, out, limit, seen, includeTwoRow = false)
        return out
    }

    internal fun parseHomePage(body: String, limit: Int): List<YtmTrack> {
        if (limit <= 0) return emptyList()
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<YtmTrack>()
        val seen = HashSet<String>()
        collectSongRows(root, out, limit, seen, includeTwoRow = true)
        return out
    }

    /**
     * Playlist/mix cards from the home feed. Only `VL…` (playlist) and
     * `RD…` (radio/mix) browse ids qualify: `MPREb_…` is an album and
     * `UC…` an artist, neither of which plays as a queue.
     */
    internal fun parseHomeMixes(body: String, limit: Int): List<AccountMix> {
        if (limit <= 0) return emptyList()
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<AccountMix>()
        val seen = HashSet<String>()
        collectMixCards(root, out, limit, seen)
        return out
    }

    private fun collectMixCards(
        element: kotlinx.serialization.json.JsonElement,
        out: MutableList<AccountMix>,
        limit: Int,
        seen: MutableSet<String>,
    ) {
        if (out.size >= limit) return
        val obj = (element as? JsonObject) ?: return
        obj.getObject("musicTwoRowItemRenderer")?.let { renderer ->
            val browseId = renderer.getObject("navigationEndpoint")
                ?.getObject("browseEndpoint")?.getString("browseId")
            if (browseId != null && (browseId.startsWith("VL") || browseId.startsWith("RD"))) {
                val title = renderer.getObject("title")?.getArray("runs")
                    ?.mapNotNull { it.asObject()?.getString("text") }
                    ?.joinToString("")?.trim()?.takeIf { it.isNotEmpty() }
                val subtitle = renderer.getObject("subtitle")?.getArray("runs")
                    ?.mapNotNull { it.asObject()?.getString("text") }
                    // Runs already carry their own separators (", ", " • "):
                    // concatenate instead of joining, then tidy the bullet.
                    ?.filter { it.isNotBlank() }
                    ?.joinToString("")?.trim()
                    ?.replace(" • ", " · ")?.takeIf { it.isNotEmpty() }
                if (title != null && seen.add(browseId)) {
                    out.add(AccountMix(browseId, title, subtitle, thumbnail(renderer)))
                }
            }
        }
        for ((key, child) in obj.entries) {
            if (out.size >= limit) break
            if (key == "musicTwoRowItemRenderer") continue
            runCatching {
                for (item in child.jsonArray) collectMixCards(item, out, limit, seen)
            }.getOrNull() ?: runCatching {
                collectMixCards(child, out, limit, seen)
            }
        }
    }

    /** Best-effort account name: the first `accountName` string anywhere in the tree. */
    internal fun findAccountName(element: kotlinx.serialization.json.JsonElement): String? {
        val obj = (element as? JsonObject)
        if (obj != null) {
            obj["accountName"]?.let { value ->
                runCatching { value.jsonPrimitive.content }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { return it }
            }
            for ((key, child) in obj.entries) {
                if (key == "accountName") continue
                findAccountName(child)?.let { return it }
            }
            return null
        }
        (element as? JsonArray)?.let { arr ->
            for (item in arr) findAccountName(item)?.let { return it }
        }
        return null
    }

    private fun collectSongRows(
        element: kotlinx.serialization.json.JsonElement,
        out: MutableList<YtmTrack>,
        limit: Int,
        seen: MutableSet<String>,
        includeTwoRow: Boolean,
    ) {
        if (out.size >= limit) return
        val obj = (element as? JsonObject) ?: return
        obj.getObject("musicResponsiveListItemRenderer")?.let { renderer ->
            parseSongRow(renderer)?.let { if (seen.add(it.videoId) && out.size < limit) out.add(it) }
        }
        if (includeTwoRow) {
            obj.getObject("musicTwoRowItemRenderer")?.let { renderer ->
                parseTwoRowItem(renderer)?.let { if (seen.add(it.videoId) && out.size < limit) out.add(it) }
            }
        }
        for ((key, child) in obj.entries) {
            if (out.size >= limit) break
            if (key == "musicResponsiveListItemRenderer" || key == "musicTwoRowItemRenderer") continue
            runCatching {
                for (item in child.jsonArray) collectSongRows(item, out, limit, seen, includeTwoRow)
            }.getOrNull() ?: runCatching {
                collectSongRows(child, out, limit, seen, includeTwoRow)
            }
        }
    }

    private fun parseSongRow(renderer: JsonObject): YtmTrack? {
        val flexColumns = renderer.getArray("flexColumns")?.mapNotNull {
            it.asObject()?.getObject("musicResponsiveListItemFlexColumnRenderer")
        } ?: return null
        val titleRuns = flexColumns.getOrNull(0)?.getObject("text")?.getArray("runs")
            ?.mapNotNull { it.asObject() } ?: return null
        val title = titleRuns.firstOrNull()?.getString("text")?.takeIf { it.isNotBlank() } ?: return null
        val videoId = renderer.getObject("playlistItemData")?.getString("videoId")
            ?: titleRuns.firstOrNull()?.getObject("navigationEndpoint")
                ?.getObject("watchEndpoint")?.getString("videoId")
            ?: renderer.getObject("overlay")
                ?.getObject("musicItemThumbnailOverlayRenderer")
                ?.getObject("content")?.getObject("musicPlayButtonRenderer")
                ?.getObject("playNavigationEndpoint")?.getObject("watchEndpoint")?.getString("videoId")
            ?: return null
        val artistRuns = flexColumns.getOrNull(1)?.getObject("text")?.getArray("runs")
            ?.mapNotNull { it.asObject() } ?: emptyList()
        val texts = artistRuns.mapNotNull { it.getString("text") }
            .filter { it.trim() != "•" && it.isNotBlank() }
        val artist = texts.firstOrNull { !isMetadata(it) }
        // The artist run usually links straight to the channel page; keep
        // its UC id so later rows/merges can resolve the name for free.
        val artistId = artistRuns.firstOrNull { run ->
            val pageType = run.getObject("navigationEndpoint")?.getObject("browseEndpoint")
                ?.getObject("browseEndpointContextSupportedConfigs")
                ?.getObject("browseEndpointContextMusicConfig")
                ?.getString("pageType")
            pageType == "MUSIC_PAGE_TYPE_ARTIST" || pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL"
        }?.getObject("navigationEndpoint")?.getObject("browseEndpoint")?.getString("browseId")
            ?.takeIf { it.startsWith("UC") }
        // Duration usually rides the second column's runs (liked rows), but
        // album/playlist rows park it in later flex columns or the fixed
        // column — scan those too before giving up on it.
        val extraTexts = flexColumns.drop(2).flatMap { col ->
            col.getObject("text")?.getArray("runs")
                ?.mapNotNull { it.asObject()?.getString("text") } ?: emptyList()
        } + (renderer.getArray("fixedColumns")?.flatMap { fixed ->
            fixed.asObject()?.getObject("musicResponsiveListItemFixedColumnRenderer")
                ?.getObject("text")?.getArray("runs")
                ?.mapNotNull { it.asObject()?.getString("text") } ?: emptyList()
        } ?: emptyList())
        val durationMs = (texts + extraTexts).lastOrNull { DURATION_REGEX.matches(it) }
            ?.let { parseDurationToMs(it) }
        // Album rows carry the album name in the third flex column (before
        // the duration run). Harmless on liked rows, which have no third
        // column — and it is the only album-name source on lean playlist
        // responses, whose headers often carry no title at all. Artist
        // top-song rows put the PLAY COUNT in that column instead
        // ("2.7B plays"), so metadata runs must be skipped or the album
        // comes back as a play count.
        val album = flexColumns.drop(2).flatMap { col ->
            col.getObject("text")?.getArray("runs")
                ?.mapNotNull { it.asObject()?.getString("text") } ?: emptyList()
        }.firstOrNull {
            it.isNotBlank() && it.trim() != "•" && !DURATION_REGEX.matches(it) && !isMetadata(it)
        }
        return YtmTrack(
            videoId = videoId,
            title = title,
            artist = artist,
            durationMs = durationMs,
            thumbnailUrl = thumbnail(renderer),
            album = album,
            artistId = artistId,
        )
    }

    private fun parseTwoRowItem(renderer: JsonObject): YtmTrack? {
        val videoId = renderer.getObject("navigationEndpoint")
            ?.getObject("watchEndpoint")?.getString("videoId")
            ?: renderer.getObject("overlay")
                ?.getObject("musicItemThumbnailOverlayRenderer")
                ?.getObject("content")?.getObject("musicPlayButtonRenderer")
                ?.getObject("playNavigationEndpoint")?.getObject("watchEndpoint")?.getString("videoId")
            ?: return null
        val title = renderer.getObject("title")?.getArray("runs")
            ?.mapNotNull { it.asObject()?.getString("text") }?.joinToString("")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val artist = renderer.getObject("subtitle")?.getArray("runs")
            ?.mapNotNull { it.asObject()?.getString("text") }
            ?.firstOrNull { it.trim() != "•" && it.isNotBlank() && !isMetadata(it) }
        return YtmTrack(
            videoId = videoId,
            title = title,
            artist = artist,
            thumbnailUrl = thumbnail(renderer),
        )
    }

    private fun isMetadata(text: String): Boolean =
        DURATION_REGEX.matches(text) ||
            ACC_VIEWS_PLAYS_RE.matches(text) ||
            ACC_LIKES_RE.matches(text) ||
            ACC_DATE_DMY_RE.matches(text) ||
            ACC_DATE_MDY_RE.matches(text)

    /** Largest thumbnail URL inside the page header (album/playlist cover). */
    internal fun headerThumbnail(root: kotlinx.serialization.json.JsonElement): String? {
        val headerKeys = setOf(
            "musicDetailHeaderRenderer", "musicImmersiveHeaderRenderer",
            "musicVisualHeaderRenderer", "musicResponsiveHeaderRenderer",
            "musicEditablePlaylistDetailHeaderRenderer", "musicHeaderRenderer",
        )
        fun findHeader(element: kotlinx.serialization.json.JsonElement): JsonObject? {
            val obj = (element as? JsonObject)
            if (obj != null) {
                for (k in headerKeys) obj[k]?.let { return (it as? JsonObject) }
                for ((_, child) in obj) findHeader(child)?.let { return it }
                return null
            }
            (element as? JsonArray)?.let { arr ->
                for (item in arr) findHeader(item)?.let { return it }
            }
            return null
        }
        val header = findHeader(root) ?: return null
        val renderer = findThumbnailRenderer(header) ?: return null
        return largestThumbnailUrl(renderer)
    }

    private fun largestThumbnailUrl(renderer: JsonObject): String? =
        renderer.getObject("thumbnail")
            ?.getArray("thumbnails")?.mapNotNull { el ->
                val o = el.asObject() ?: return@mapNotNull null
                val url = o.getString("url") ?: return@mapNotNull null
                val width = o.get("width")?.let { runCatching { it.jsonPrimitive.content.toInt() }.getOrNull() } ?: 0
                width to url
            }?.maxByOrNull { it.first }?.second

    private fun thumbnail(renderer: JsonObject): String? {
        // Liked/playlist rows use `thumbnail`, home shelves use
        // `thumbnailRenderer`; both wrap a musicThumbnailRenderer. Album rows
        // nest it somewhere else entirely (they used to come back with no
        // artwork at all), so fall back to the first thumbnail renderer
        // anywhere in the row instead of only the two classic paths.
        val musicThumb = renderer.getObject("thumbnail")?.getObject("musicThumbnailRenderer")
            ?: renderer.getObject("thumbnailRenderer")?.getObject("musicThumbnailRenderer")
            ?: findThumbnailRenderer(renderer)
        return musicThumb?.let(::largestThumbnailUrl)
    }

    /** Deep search for a thumbnail renderer (album/playlist rows nest it). */
    private fun findThumbnailRenderer(element: kotlinx.serialization.json.JsonElement): JsonObject? {
        val obj = (element as? JsonObject) ?: return null
        for (key in listOf("musicThumbnailRenderer", "croppedSquareThumbnailRenderer")) {
            obj[key]?.let { return (it as? JsonObject) }
        }
        for ((_, child) in obj) {
            findThumbnailRenderer(child)?.let { return it }
        }
        (element as? JsonArray)?.let { arr ->
            for (item in arr) findThumbnailRenderer(item)?.let { return it }
        }
        return null
    }

    /** First continuation token in the tree (playlist shelves use continuationCommand.token). */
    internal fun findContinuationToken(element: kotlinx.serialization.json.JsonElement): String? {
        val obj = (element as? JsonObject)
        if (obj != null) {
            obj["continuation"]?.let {
                runCatching { it.jsonPrimitive.content }.getOrNull()
                    ?.takeIf { token -> token.length > 10 }?.let { return it }
            }
            obj["continuationCommand"]?.let { command ->
                runCatching { command.jsonObject["token"]?.jsonPrimitive?.content }.getOrNull()
                    ?.takeIf { it.length > 10 }?.let { return it }
            }
            for ((key, child) in obj.entries) {
                if (key == "continuation" || key == "continuationCommand") continue
                findContinuationToken(child)?.let { return it }
            }
            return null
        }
        (element as? JsonArray)?.let { arr ->
            for (item in arr) findContinuationToken(item)?.let { return it }
        }
        return null
    }

    // ------------------------------------------------------------------
    // HTTP
    // ------------------------------------------------------------------

    private suspend fun browse(
        browseId: String,
        continuation: String?,
        cookie: String?,
        authUser: Int = YoutubeSession.authUser,
    ): String {
        val body = if (continuation != null) {
            """{"context":{"client":{"clientName":"WEB_REMIX","clientVersion":"${YTMusicService.clientVersion()}","hl":"en","gl":"US"}},"continuation":"$continuation"}"""
        } else {
            """{"context":{"client":{"clientName":"WEB_REMIX","clientVersion":"${YTMusicService.clientVersion()}","hl":"en","gl":"US"}},"browseId":"$browseId"}"""
        }
        val url = "$BROWSE_URL?alt=json&key=${YTMusicService.API_KEY}"
        postJson?.let { return it(url, body, cookie) }
        return postOnce(url, body, cookie, authUser)
    }

    /** Shared with [YTMusicService] (see [InnerTubeHttp]) - one warm pool for all InnerTube calls. */
    private val http: okhttp3.OkHttpClient get() = InnerTubeHttp.client

    private suspend fun postOnce(
        url: String,
        body: String,
        cookie: String?,
        authUser: Int = YoutubeSession.authUser,
    ): String {
        // YouTube answers 429/5xx or drops the socket during its own hiccups.
        // One failed POST used to surface as an empty screen on the watch, so
        // retry the read with a short exponential backoff (guarded: a bad
        // cookie's 401/403 must fail immediately instead of hammering).
        var attempt = 0
        while (true) {
            try {
                return postOnceAttempt(url, body, cookie, authUser)
            } catch (e: java.io.IOException) {
                val status = Regex("HTTP (\\d{3})").find(e.message ?: "")
                    ?.groupValues?.get(1)?.toIntOrNull()
                val retryable = status?.let(::shouldRetryUpstream) ?: true
                if (!retryable || attempt >= UPSTREAM_MAX_RETRIES) throw e
                attempt++
                kotlinx.coroutines.delay(upstreamBackoffMs(attempt))
                log.info("YouTube Music retry {}/{} after: {}", attempt, UPSTREAM_MAX_RETRIES, e.message)
            }
        }
    }

    private suspend fun postOnceAttempt(
        url: String,
        body: String,
        cookie: String?,
        authUser: Int = YoutubeSession.authUser,
    ): String {
        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Accept", "*/*")
            .header("Origin", "https://music.youtube.com")
            .header("User-Agent", USER_AGENT)
            // Authenticated requests must name the browser account and the
            // YouTube client, exactly like music.youtube.com does; without
            // these a valid cookie can be answered with the guest page.
            .header("X-Goog-AuthUser", authUser.toString())
            .header("X-YouTube-Client-Name", "67")
            .header("X-YouTube-Client-Version", YTMusicService.clientVersion())
        cookie?.let {
            builder.header("Cookie", it)
            sapisidHash(it, "https://music.youtube.com", now())?.let { auth ->
                builder.header("Authorization", auth)
            }
        }
        val req = builder.post(body.toRequestBody("application/json".toMediaType())).build()
        val resp = http.awaitText(req, REQUEST_TIMEOUT_MS)
        if (resp.code != 200) {
            throw java.io.IOException("YouTube Music returned HTTP ${resp.code}")
        }
        val responseBody = resp.body
        FixtureDumper.dump(FixtureDumper.kindFromUrl(url), responseBody)
        return responseBody
    }

    private fun cache(status: AccountStatus) {
        cachedStatus = status
        cachedAt = now()
    }

    private fun JsonObject.getObject(key: String): JsonObject? =
        get(key)?.let { (it as? JsonObject) }

    private fun JsonObject.getArray(key: String) =
        get(key)?.let { (it as? JsonArray) }

    private fun JsonObject.getString(key: String): String? =
        get(key)?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }

    private fun kotlinx.serialization.json.JsonElement.asObject(): JsonObject? =
        runCatching { jsonObject }.getOrNull()
}
