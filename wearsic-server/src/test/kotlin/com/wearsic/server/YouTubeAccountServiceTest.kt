package com.wearsic.server

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class YouTubeAccountServiceTest {

    @AfterTest
    fun clearSession() {
        YoutubeSession.cookie = null
    }

    // ---- cookie normalization -------------------------------------------

    @Test
    fun `normalizeCookie keeps a bare signed-in cookie`() {
        val cookie = "SID=abc; HSID=def; SSID=ghi; SAPISID=jkl"
        assertEquals(cookie, YouTubeAccountService.normalizeCookie(cookie))
    }

    @Test
    fun `normalizeCookie extracts the Cookie line from a pasted header block`() {
        val block = """
            GET /youtubei/v1/browse HTTP/2
            Host: music.youtube.com
            User-Agent: Mozilla/5.0
            Cookie: SID=abc; HSID=def; SAPISID=jkl
            Authorization: SAPISIDHASH 123
        """.trimIndent()
        assertEquals(
            "SID=abc; HSID=def; SAPISID=jkl",
            YouTubeAccountService.normalizeCookie(block),
        )
    }

    @Test
    fun `normalizeCookie rejects a visitor cookie with no login ids`() {
        assertNull(YouTubeAccountService.normalizeCookie("VISITOR_INFO1_LIVE=xyz; YSC=abc"))
    }

    @Test
    fun `normalizeCookie rejects blank input`() {
        assertNull(YouTubeAccountService.normalizeCookie("   "))
    }

    @Test
    fun `normalizeCookie accepts the secure 3PSID variant`() {
        val cookie = "__Secure-3PSID=abc; __Secure-3PAPISID=def"
        assertEquals(cookie, YouTubeAccountService.normalizeCookie(cookie))
    }

    @Test
    fun `normalizeCookie reads a JSON array export`() {
        val json = """
        [
          {"name": "SID", "value": "sid1", "domain": ".youtube.com", "path": "/"},
          {"name": "HSID", "value": "hsid1", "domain": ".youtube.com"},
          {"name": "other_tracker", "value": "x", "domain": ".example.com"},
          {"name": "SAPISID", "value": "sapi1", "domain": ".google.com"}
        ]
        """.trimIndent()
        assertEquals("SID=sid1; HSID=hsid1; SAPISID=sapi1", YouTubeAccountService.normalizeCookie(json))
    }

    @Test
    fun `normalizeCookie reads a Playwright storage state`() {
        val json = """
        {"cookies": [{"name": "SID", "value": "a"}, {"name": "SAPISID", "value": "b"}], "origins": []}
        """.trimIndent()
        assertEquals("SID=a; SAPISID=b", YouTubeAccountService.normalizeCookie(json))
    }

    @Test
    fun `normalizeCookie reads a flat JSON map`() {
        assertEquals(
            "SID=abc; HSID=def",
            YouTubeAccountService.normalizeCookie("""{"SID": "abc", "HSID": "def"}"""),
        )
    }

    @Test
    fun `normalizeCookie reads a Netscape cookies file`() {
        val netscape = """
            # Netscape HTTP Cookie File
            .youtube.com	TRUE	/	TRUE	1850000000	SID	sid1
            .youtube.com	TRUE	/	TRUE	1850000000	HSID	hsid1
            #HttpOnly_.google.com	TRUE	/	TRUE	1850000000	SAPISID	sapi1
            .example.com	TRUE	/	FALSE	1850000000	ad	x
        """.trimIndent()
        assertEquals("SID=sid1; HSID=hsid1; SAPISID=sapi1", YouTubeAccountService.normalizeCookie(netscape))
    }

    @Test
    fun `normalizeCookie rejects JSON and Netscape exports without a login cookie`() {
        assertNull(YouTubeAccountService.normalizeCookie("""[{"name":"VISITOR_INFO1_LIVE","value":"x"}]"""))
        assertNull(
            YouTubeAccountService.normalizeCookie(
                ".youtube.com\tTRUE\t/\tTRUE\t1850000000\tVISITOR_INFO1_LIVE\tx"
            )
        )
    }

    @Test
    fun `sapisidHash builds Google's SAPISIDHASH proof`() {
        val header = YouTubeAccountService.sapisidHash(
            "SID=x; SAPISID=abc; HSID=y", "https://music.youtube.com", 1_700_000_000_000,
        )
        val expected = java.security.MessageDigest.getInstance("SHA-1")
            .digest("1700000000000 abc https://music.youtube.com".toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertEquals("SAPISIDHASH 1700000000000_$expected", header)
    }

    @Test
    fun `sapisidHash is null without a SAPISID cookie`() {
        assertNull(YouTubeAccountService.sapisidHash("SID=x", "https://music.youtube.com", 1L))
    }

    // ---- parsing ---------------------------------------------------------

    @Test
    fun `parseLikedPage extracts songs with artist duration and thumbnail`() {
        val service = YouTubeAccountService()
        val tracks = service.parseLikedPage(LIKED_FIXTURE, 10)
        assertEquals(listOf("abc123", "def456"), tracks.map { it.videoId })
        assertEquals("Song One", tracks[0].title)
        assertEquals("Artist One", tracks[0].artist)
        assertEquals(225_000L, tracks[0].durationMs)
        assertEquals("https://img/2.jpg", tracks[0].thumbnailUrl)
        assertEquals("Song Two", tracks[1].title)
    }

    @Test
    fun `parseLikedPage respects the limit and dedupes`() {
        val service = YouTubeAccountService()
        assertEquals(1, service.parseLikedPage(LIKED_FIXTURE, 1).size)
        assertEquals(
            listOf("abc123"),
            service.parseLikedPage(LIKED_DUPLICATE_FIXTURE, 10).map { it.videoId },
        )
    }

    @Test
    fun `parseHomePage keeps song shelves and drops browse-only cards`() {
        val service = YouTubeAccountService()
        val tracks = service.parseHomePage(HOME_FIXTURE, 10)
        // The album card (browseEndpoint only) must never become a song.
        assertEquals(listOf("home1", "quick1"), tracks.map { it.videoId })
        assertEquals("Home Song", tracks[0].title)
        assertEquals("Home Artist", tracks[0].artist)
        assertEquals("Quick Pick", tracks[1].title)
    }

    @Test
    fun `parseHomeMixes keeps playlist cards and drops albums`() {
        val service = YouTubeAccountService()
        val mixes = service.parseHomeMixes(HOME_FIXTURE, 10)
        assertEquals(listOf("VLPLtestmix"), mixes.map { it.id })
        assertEquals("My Mix", mixes[0].title)
        assertEquals("https://img/mix.jpg", mixes[0].thumbnailUrl)
    }

    @Test
    fun `parseMixedForYou keeps the real mix cards and drops Liked Music`() {
        val service = YouTubeAccountService()
        val mixes = service.parseMixedForYou(MIXED_FOR_YOU_FIXTURE, 10)
        assertEquals(listOf("VLRDTMAK5uy_supermix", "VLRDTMAK5uy_mix1"), mixes.map { it.id })
        assertEquals("My Supermix", mixes[0].title)
        assertEquals("Drake, Silo", mixes[0].subtitle)
        assertEquals("https://music.youtube.com/image/mixart?r=abc", mixes[0].thumbnailUrl)
    }

    @Test
    fun `mixes prefer the real YT Music mix cards over song-seeded radios`() {
        val service = YouTubeAccountService()
        // HOME_FIXTURE carries one real mix card (VLPLtestmix). The old
        // implementation ignored it and built RDAMVM radios from home songs,
        // which is why every mix looked generic and repeated.
        val mixes = service.mixesFromPage(HOME_FIXTURE, 10)
        assertEquals(listOf("VLPLtestmix"), mixes.map { it.id })
    }

    @Test
    fun `findAccountName returns the account chip name`() {
        val service = YouTubeAccountService()
        val root = service.let {
            kotlinx.serialization.json.Json.parseToJsonElement(HOME_FIXTURE)
        }
        assertEquals("Test User", service.findAccountName(root))
    }

    @Test
    fun `findContinuationToken reads continuationCommand tokens`() {
        val service = YouTubeAccountService()
        val root = kotlinx.serialization.json.Json.parseToJsonElement(LIKED_FIXTURE)
        assertEquals("CONTINUATION_TOKEN_1234567890", service.findContinuationToken(root))
    }

    @Test
    fun `garbage responses parse to empty lists`() {
        val service = YouTubeAccountService()
        assertTrue(service.parseLikedPage("<html>not json</html>", 10).isEmpty())
        assertTrue(service.parseHomePage("{}", 10).isEmpty())
        assertNull(service.findAccountName(kotlinx.serialization.json.Json.parseToJsonElement("{}")))
    }

    @Test
    fun `parseHomeShelves keeps shelf titles and their songs`() {
        val shelves = YouTubeAccountService().parseHomeShelves(HOME_SHELVES_FIXTURE, 5, 10)
        assertEquals(listOf("Song mixes", "Trending songs for you"), shelves.map { it.title })
        assertEquals(listOf("s1", "s2"), shelves[0].tracks.map { it.videoId })
        assertEquals(listOf("s3"), shelves[1].tracks.map { it.videoId })
    }

    @Test
    fun `parseHomeShelves respects the shelf and per-shelf limits`() {
        val service = YouTubeAccountService()
        assertEquals(1, service.parseHomeShelves(HOME_SHELVES_FIXTURE, 1, 10).size)
        assertEquals(1, service.parseHomeShelves(HOME_SHELVES_FIXTURE, 5, 1)[0].tracks.size)
    }

    @Test
    fun `mixesFromHome turns home songs into radio mix cards`() {
        val mixes = YouTubeAccountService().mixesFromHome(HOME_FIXTURE, 10)
        assertEquals(listOf("RDAMVMhome1", "RDAMVMquick1"), mixes.map { it.id })
        assertEquals("Home Song", mixes[0].title)
        assertTrue(mixes[0].subtitle.orEmpty().startsWith("Mix"))
    }

    @Test
    fun `parseRadioTracks reads the radio queue`() {
        val service = YouTubeAccountService()
        val tracks = service.parseRadioTracks(RADIO_FIXTURE, 10)
        assertEquals(listOf("r1", "r2"), tracks.map { it.videoId })
        assertEquals("Radio One", tracks[0].title)
        assertEquals("Artist A", tracks[0].artist)
        assertEquals(180_000L, tracks[0].durationMs)
        assertEquals("https://img/r1.jpg", tracks[0].thumbnailUrl)
        assertEquals(1, service.parseRadioTracks(RADIO_FIXTURE, 1).size)
    }

    @Test
    fun `parseRadioTracks drops the same song queued from another upload`() {
        val service = YouTubeAccountService()
        // Same title+artist, different video ids: YouTube radio repeats a song
        // through its "audio" and "video" uploads. A mix must show it once.
        val body = """
            {"contents":{"playlistPanelRenderer":{"contents":[
              {"playlistPanelVideoRenderer":{"videoId":"aaa",
                "title":{"runs":[{"text":"Song One"}]},
                "longBylineText":{"runs":[{"text":"Artist A"}]}}},
              {"playlistPanelVideoRenderer":{"videoId":"bbb",
                "title":{"runs":[{"text":"Song One"}]},
                "longBylineText":{"runs":[{"text":"Artist A"}]}}},
              {"playlistPanelVideoRenderer":{"videoId":"ccc",
                "title":{"runs":[{"text":"Song Two"}]},
                "longBylineText":{"runs":[{"text":"Artist B"}]}}}
            ]}}}
        """.trimIndent()
        assertEquals(listOf("aaa", "ccc"), service.parseRadioTracks(body, 10).map { it.videoId })
    }

    @Test
    fun `likeEndpoint maps ratings to YouTube endpoints`() {
        val service = YouTubeAccountService()
        assertEquals("like/like", service.likeEndpoint("LIKE"))
        assertEquals("like/dislike", service.likeEndpoint("dislike"))
        assertEquals("like/removelike", service.likeEndpoint("INDIFFERENT"))
    }

    // ---- playlist edits + library ---------------------------------------

    private val playlistsFixture = """
        {"contents":{"singleColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":
        {"sectionListRenderer":{"contents":[{"musicShelfRenderer":{"contents":[
          {"musicTwoRowItemRenderer":{
            "title":{"runs":[{"text":"Road trip"}]},
            "subtitle":{"runs":[{"text":"Playlist"},{"text":" • "},{"text":"12 songs"}]},
            "navigationEndpoint":{"browseEndpoint":{"browseId":"VLPLabc123"}}}},
          {"musicTwoRowItemRenderer":{
            "title":{"runs":[{"text":"Some Album"}]},
            "navigationEndpoint":{"browseEndpoint":{"browseId":"MPREb_xyz"}}}}
        ]}}]}}}}]}}}
    """.trimIndent()

    @Test
    fun `parseAccountPlaylists keeps real playlist cards and drops albums`() {
        val service = YouTubeAccountService()
        val playlists = service.parseAccountPlaylists(playlistsFixture, limit = 10)
        assertEquals(1, playlists.size)
        assertEquals("VLPLabc123", playlists[0].id)
        assertEquals("Road trip", playlists[0].title)
        assertEquals("Playlist · 12 songs", playlists[0].subtitle)
    }

    private val artistsFixture = """
        {"contents":{"musicShelfRenderer":{"contents":[
          {"musicTwoRowItemRenderer":{
            "title":{"runs":[{"text":"Arijit Singh"}]},
            "subtitle":{"runs":[{"text":"Artist"},{"text":" • "},{"text":"2.1M subscribers"}]},
            "navigationEndpoint":{"browseEndpoint":{"browseId":"UCar1j1"}}}},
          {"musicTwoRowItemRenderer":{
            "title":{"runs":[{"text":"A Playlist"}]},
            "navigationEndpoint":{"browseEndpoint":{"browseId":"VLPLxyz"}}}}
        ]}}}
    """.trimIndent()

    @Test
    fun `parseAccountArtists keeps channel cards and drops playlists`() {
        val service = YouTubeAccountService()
        val artists = service.parseAccountArtists(artistsFixture, limit = 10)
        assertEquals(1, artists.size)
        assertEquals("UCar1j1", artists[0].id)
        assertEquals("Arijit Singh", artists[0].name)
        assertEquals("Artist · 2.1M subscribers", artists[0].subtitle)
        assertTrue(service.parseAccountArtists(artistsFixture, limit = 0).isEmpty())
    }

    @Test
    fun `looksLikeChannelId distinguishes ids from names`() {
        val service = YouTubeAccountService()
        assertTrue(service.looksLikeChannelId("UCabcdefghijklmnopqrstuv"))
        assertFalse(service.looksLikeChannelId("Arijit Singh"))
        assertFalse(service.looksLikeChannelId("AZALI"))
    }

    @Test
    fun `parseArtistBrowseId prefers the exact artist match`() {
        val service = YouTubeAccountService()
        val body = """
            {"contents":{"musicShelfRenderer":{"contents":[
              {"musicResponsiveListItemRenderer":{
                "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Other Channel"}]}}}],
                "navigationEndpoint":{"browseEndpoint":{"browseId":"UCother0000000000000000",
                  "browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_USER_CHANNEL"}}}}}},
              {"musicResponsiveListItemRenderer":{
                "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Arijit Singh"}]}}}],
                "navigationEndpoint":{"browseEndpoint":{"browseId":"UCarijit000000000000000",
                  "browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_ARTIST"}}}}}}
            ]}}}
        """.trimIndent()
        assertEquals(
            "UCarijit000000000000000",
            service.parseArtistBrowseId(body, "arijit singh"),
        )
    }

    @Test
    fun `parseArtistBrowseIds prefers the top result card`() {
        val service = YouTubeAccountService()
        val body = """
            {"contents":{"sectionListRenderer":{"contents":[
              {"musicCardShelfRenderer":{
                "title":{"runs":[{"text":"KR${'$'}NA"}]},
                "onTap":{"browseEndpoint":{"browseId":"UCtop000000000000000000"}}}},
              {"musicShelfRenderer":{"contents":[
                {"musicResponsiveListItemRenderer":{
                  "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Someone Else"}]}}}],
                  "navigationEndpoint":{"browseEndpoint":{"browseId":"UCother0000000000000000",
                    "browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_ARTIST"}}}}}}
              ]}}
            ]}}}
        """.trimIndent()
        assertEquals(
            listOf("UCtop000000000000000000", "UCother0000000000000000"),
            service.parseArtistBrowseIds(body, "KR${'$'}NA"),
        )
    }

    @Test
    fun `parseArtistBrowseId returns null without a channel`() {
        val service = YouTubeAccountService()
        assertNull(service.parseArtistBrowseId("""{"contents":{}}""", "Nobody"))
    }

    @Test
    fun `parseArtistAlbums keeps album and single cards`() {
        val service = YouTubeAccountService()
        val body = """
            {"contents":{"musicCarouselShelfRenderer":{"contents":[
              {"musicTwoRowItemRenderer":{
                "title":{"runs":[{"text":"Substance"}]},
                "subtitle":{"runs":[{"text":"Album"},{"text":" • "},{"text":"2023"}]},
                "navigationEndpoint":{"browseEndpoint":{"browseId":"MPREb_album1"}}}},
              {"musicTwoRowItemRenderer":{
                "title":{"runs":[{"text":"Hola Amigo"}]},
                "subtitle":{"runs":[{"text":"Single"},{"text":" • "},{"text":"2024"}]},
                "navigationEndpoint":{"browseEndpoint":{"browseId":"MPREb_single1"}}}},
              {"musicTwoRowItemRenderer":{
                "title":{"runs":[{"text":"A Playlist"}]},
                "navigationEndpoint":{"browseEndpoint":{"browseId":"VLPLxyz"}}}}
            ]}}}
        """.trimIndent()
        val albums = service.parseArtistAlbums(body, limit = 10)
        assertEquals(2, albums.size)
        assertEquals("MPREb_album1", albums[0].id)
        assertEquals("Substance", albums[0].title)
        assertEquals("Album · 2023", albums[0].subtitle)
        assertEquals("MPREb_single1", albums[1].id)
        assertTrue(service.parseArtistAlbums(body, limit = 0).isEmpty())
    }

    @Test
    fun `parseArtistHeader reads the portrait name and description`() {
        val service = YouTubeAccountService()
        val body = """
            {"header":{"musicImmersiveHeaderRenderer":{
              "title":{"runs":[{"text":"Arijit Singh"}]},
              "description":{"runs":[{"text":"Indian playback singer"}]},
              "thumbnail":{"musicThumbnailRenderer":{"thumbnail":{"thumbnails":[
                {"url":"https://img/small.jpg","width":60},
                {"url":"https://img/large.jpg","width":544}]}}}}}}
        """.trimIndent()
        val header = service.parseArtistHeader(
            kotlinx.serialization.json.Json.parseToJsonElement(body)
        )
        assertEquals("Arijit Singh", header?.name)
        assertEquals("Indian playback singer", header?.subtitle)
        assertEquals("https://img/large.jpg", header?.thumbnailUrl)
    }

    @Test
    fun `parseArtistHeader returns null without a header`() {
        val service = YouTubeAccountService()
        val header = service.parseArtistHeader(
            kotlinx.serialization.json.Json.parseToJsonElement("""{"contents":{}}""")
        )
        assertNull(header)
    }

    @Test
    fun `parseAccountPlaylists respects the limit`() {
        val service = YouTubeAccountService()
        assertTrue(service.parseAccountPlaylists(playlistsFixture, limit = 0).isEmpty())
    }

    private val playlistItemsFixture = """
        {"contents":{"musicPlaylistShelfRenderer":{"contents":[
          {"musicResponsiveListItemRenderer":{"playlistItemData":{
            "videoId":"vid123","playlistSetVideoId":"set123"}}},
          {"musicResponsiveListItemRenderer":{"playlistItemData":{
            "videoId":"vid456","playlistSetVideoId":"set456"}}}
        ]}}}
    """.trimIndent()

    @Test
    fun `parsePlaylistSetVideoIds maps each song to its removal token`() {
        val service = YouTubeAccountService()
        val ids = service.parsePlaylistSetVideoIds(playlistItemsFixture)
        assertEquals("set123", ids["vid123"])
        assertEquals("set456", ids["vid456"])
        assertEquals(2, ids.size)
    }

    @Test
    fun `playlistActionJson shapes add and remove actions`() {
        val service = YouTubeAccountService()
        assertEquals(
            """{"action":"ADD_VIDEO","addedVideoId":"vid123"}""",
            service.playlistActionJson("ADD_VIDEO", "vid123"),
        )
        assertEquals(
            """{"action":"REMOVE_VIDEO","removedVideoId":"vid123","setVideoId":"set123"}""",
            service.playlistActionJson("REMOVE_VIDEO", "vid123", "set123"),
        )
    }

    @Test
    fun `editPlaylistBody carries the playlist and every action`() {
        val service = YouTubeAccountService()
        val body = service.editPlaylistBody(
            "PLabc",
            listOf(
                service.playlistActionJson("ADD_VIDEO", "vid1"),
                service.playlistActionJson("REMOVE_VIDEO", "vid2", "set2"),
            ),
        )
        assertTrue(body.contains(""""playlistId":"PLabc""""))
        assertTrue(body.contains(""""addedVideoId":"vid1""""))
        assertTrue(body.contains(""""setVideoId":"set2""""))
    }

    @Test
    fun `editablePlaylistId strips the app prefix and browse prefix`() {
        val service = YouTubeAccountService()
        assertEquals("PLabc123", service.editablePlaylistId("VLPLabc123"))
        assertEquals("PLabc123", service.editablePlaylistId("account:playlist:VLPLabc123"))
        assertEquals("PLabc123", service.editablePlaylistId("account:playlist:PLabc123"))
    }

    @Test
    fun `isLikedPlaylist recognizes every liked-songs reference`() {
        val service = YouTubeAccountService()
        assertTrue(service.isLikedPlaylist("account:liked"))
        assertTrue(service.isLikedPlaylist("VLLM"))
        assertTrue(service.isLikedPlaylist("LM"))
        assertFalse(service.isLikedPlaylist("VLPLabc123"))
    }

    @Test
    fun `libraryEndpoint and libraryBody map each library type`() {
        val service = YouTubeAccountService()
        assertEquals("like/like", service.libraryEndpoint("add", "song"))
        assertEquals("like/removelike", service.libraryEndpoint("remove", "song"))
        assertEquals("subscription/subscribe", service.libraryEndpoint("add", "artist"))
        assertEquals("subscription/unsubscribe", service.libraryEndpoint("remove", "artist"))
        assertTrue(service.libraryBody("add", "artist", "UCxyz").contains(""""channelIds":["UCxyz"]"""))
        assertTrue(service.libraryBody("add", "playlist", "VLPLabc").contains(""""playlistId":"VLPLabc""""))
        assertTrue(service.libraryBody("add", "album", "MPREb_x").contains(""""browseId":"MPREb_x""""))
        assertTrue(service.libraryBody("remove", "song", "vid123").contains(""""videoId":"vid123""""))
    }

    // ---- status ----------------------------------------------------------

    @Test
    fun `validateCookie reports connected with the account name`() = runBlocking {
        val service = YouTubeAccountService(postJson = { _, _, _ -> HOME_FIXTURE })
        val status = service.validateCookie("SID=abc; SAPISID=def")
        assertTrue(status.connected)
        assertEquals("Test User", status.accountName)
        assertTrue(status.hasCookie)
    }

    @Test
    fun `validateCookie reports signed out when no account name is present`() = runBlocking {
        val service = YouTubeAccountService(postJson = { _, _, _ -> "{}" })
        val status = service.validateCookie("SID=abc; SAPISID=def")
        assertFalse(status.connected)
        assertTrue(status.error.orEmpty().startsWith("Cookie is not signed in to YouTube Music"))
    }

    @Test
    fun `signed-out check probes candidates in parallel instead of sequentially`() = runBlocking {
        // Every upstream answer costs 400ms and carries no account name:
        // the guest/expired path. Sequential probing of the 4 candidate
        // indices + the library fallback would take >= 5 x 400ms = 2.0s;
        // probing the non-remembered indices concurrently bounds it to
        // roughly 3 rounds (remembered+menu, parallel rest, library).
        val service = YouTubeAccountService(postJson = { _, _, _ ->
            kotlinx.coroutines.delay(400)
            "{}"
        })
        val started = System.currentTimeMillis()
        val status = service.validateCookie("SID=abc; SAPISID=def")
        val elapsed = System.currentTimeMillis() - started
        assertFalse(status.connected)
        assertTrue(
            elapsed < 1_700,
            "signed-out check took ${elapsed}ms — candidates must probe in parallel",
        )
    }

    @Test
    fun `validateCookie surfaces HTTP errors instead of pretending to connect`() = runBlocking {
        val service = YouTubeAccountService(postJson = { _, _, _ ->
            throw java.io.IOException("YouTube Music returned HTTP 401")
        })
        val status = service.validateCookie("SID=abc; SAPISID=def")
        assertFalse(status.connected)
        assertEquals("YouTube Music returned HTTP 401", status.error)
    }

    @Test
    fun `validate caches a successful check and force bypasses it`() = runBlocking {
        var calls = 0
        val service = YouTubeAccountService(
            postJson = { _, _, _ -> calls++; HOME_FIXTURE },
            now = { 1_000L },
        )
        YoutubeSession.cookie = "SID=abc; SAPISID=def"
        assertTrue(service.validate().connected)
        assertTrue(service.validate().connected)
        // One fresh check = Home browse + the account menu (for the avatar).
        assertEquals(2, calls)
        service.validate(force = true)
        assertEquals(4, calls)
    }

    @Test
    fun `validate with no cookie reports disconnected without a call`() = runBlocking {
        var calls = 0
        val service = YouTubeAccountService(postJson = { _, _, _ -> calls++; HOME_FIXTURE })
        YoutubeSession.cookie = null
        val status = service.validate(force = true)
        assertFalse(status.hasCookie)
        assertEquals(0, calls)
    }

    @Test
    fun `likedSongs follows the continuation token`() = runBlocking {
        var calls = 0
        val service = YouTubeAccountService(postJson = { _, body, _ ->
            calls++
            if (body.contains("CONTINUATION_TOKEN_1234567890")) LIKED_PAGE_2_FIXTURE else LIKED_FIXTURE
        })
        YoutubeSession.cookie = "SID=abc; SAPISID=def"
        val tracks = service.likedSongs(limit = 10)
        assertEquals(listOf("abc123", "def456", "page2song"), tracks.map { it.videoId })
        assertEquals(2, calls)
    }

    // ---- lean playlist (album-open fast path) ----------------------------

    @Test
    fun `leanPlaylistByUrl browses the VL id and parses tracks`() = runBlocking {
        val service = YouTubeAccountService(postJson = { _, _, _ -> LIKED_FIXTURE })
        val lean = service.leanPlaylistByUrl("https://music.youtube.com/playlist?list=OLAK123")
        assertEquals("VLOLAK123", lean?.browseId)
        assertEquals(listOf("abc123", "def456"), lean?.tracks?.map { it.videoId })
    }

    @Test
    fun `leanPlaylistByUrl returns null without a list id`() = runBlocking {
        val service = YouTubeAccountService(postJson = { _, _, _ -> LIKED_FIXTURE })
        assertEquals(null, service.leanPlaylistByUrl("https://music.youtube.com/watch?v=abc12345678"))
    }

    @Test
    fun `parsePlaylistIdFromUrl extracts list values`() {
        val service = YouTubeAccountService()
        assertEquals(
            "PLxyz_-12",
            service.parsePlaylistIdFromUrl("https://www.youtube.com/watch?v=x&list=PLxyz_-12&index=3"),
        )
        assertEquals(null, service.parsePlaylistIdFromUrl("https://music.youtube.com/playlist"))
    }

    @Test
    fun `parsePlaylistTitle reads the header title`() {
        val service = YouTubeAccountService()
        val root = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"header":{"musicPlaylistHeaderRenderer":{"title":{"runs":[{"text":"My "},{"text":"Album"}]}}}}""",
        )
        assertEquals("My Album", service.parsePlaylistTitle(root))
    }

    @Test
    fun `parsePlaylistTitle reads the responsive header title`() {
        val service = YouTubeAccountService()
        val root = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"header":{"musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"Greatest Hits"}]}}}}""",
        )
        assertEquals("Greatest Hits", service.parsePlaylistTitle(root))
        val immersive = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"header":{"musicImmersiveHeaderRenderer":{"title":{"runs":[{"text":"A Night at the Opera"}]}}}}""",
        )
        assertEquals("A Night at the Opera", service.parsePlaylistTitle(immersive))
    }

    @Test
    fun `parseHeaderArtist reads the channel-linked strapline run`() {
        val service = YouTubeAccountService()
        val root = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"header":{"musicResponsiveHeaderRenderer":{
                "title":{"runs":[{"text":"FAST DREAMS"}]},
                "strapline":{"runs":[
                    {"text":"Arizona Zervas","navigationEndpoint":{"browseEndpoint":{"browseId":"UCwIGSN0zDOAIcyoh1Rg-GSw"}}},
                    {"text":" • "},{"text":"Album"},{"text":" • "},{"text":"2024"}
                ]}}}}""",
        )
        assertEquals("Arizona Zervas", service.parseHeaderArtist(root))
    }

    @Test
    fun `parseHeaderArtist reads playlist owner and rejects type-only straplines`() {
        val service = YouTubeAccountService()
        val playlist = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"header":{"musicPlaylistHeaderRenderer":{
                "owner":{"runs":[{"text":"Queen","navigationEndpoint":{"browseEndpoint":{"browseId":"UCabc123"}}}]}}}}""",
        )
        assertEquals("Queen", service.parseHeaderArtist(playlist))
        val typeOnly = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"header":{"musicResponsiveHeaderRenderer":{
                "strapline":{"runs":[{"text":"Album"},{"text":" • "},{"text":"2024"}]}}}}""",
        )
        assertNull(service.parseHeaderArtist(typeOnly))
        val none = kotlinx.serialization.json.Json.parseToJsonElement("""{"contents":[]}""")
        assertNull(service.parseHeaderArtist(none))
    }

    @Test
    fun `parseLikedPage finds duration in a later flex column`() {
        val service = YouTubeAccountService()
        val body = """
            {"contents":[{"musicResponsiveListItemRenderer":{
              "playlistItemData":{"videoId":"dur123"},
              "flexColumns":[
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Album Song"}]}}},
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"The Band"}]}}},
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Some Album"},{"text":" • "},{"text":"4:12"}]}}}
              ]
            }}]}
        """.trimIndent()
        val tracks = service.parseLikedPage(body, 10)
        assertEquals(1, tracks.size)
        assertEquals(252_000L, tracks[0].durationMs)
        assertEquals("The Band", tracks[0].artist)
        assertEquals("Some Album", tracks[0].album)
    }

    @Test
    fun `parseLikedPage reads artist top-song rows (plays column, fixed duration)`() {
        // Real shape (recorded live): flex[2] is the play count, flex[3] the
        // album, and the duration rides the fixed column. The album must
        // not come back as the play count.
        val service = YouTubeAccountService()
        val body = """
            {"contents":[{"musicResponsiveListItemRenderer":{
              "playlistItemData":{"videoId":"top123"},
              "flexColumns":[
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Bohemian Rhapsody"}]}}},
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Queen"}]}}},
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"2.7B plays"}]}}},
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"A Night At The Opera"}]}}}
              ],
              "fixedColumns":[
                {"musicResponsiveListItemFixedColumnRenderer":{"text":{"runs":[{"text":"5:55"}]}}}
              ]
            }}]}
        """.trimIndent()
        val tracks = service.parseLikedPage(body, 10)
        assertEquals(1, tracks.size)
        assertEquals(355_000L, tracks[0].durationMs)
        assertEquals("Queen", tracks[0].artist)
        assertEquals("A Night At The Opera", tracks[0].album)
    }

    @Test
    fun `mergeTrack fills the shelf row duration from the playlist row`() {
        val service = YouTubeAccountService()
        val shelf = YtmTrack(videoId = "abc123", title = "Song", artist = "Queen", album = "A Night At The Opera")
        val fromPlaylist = YtmTrack(
            videoId = "abc123", title = "Song", artist = "Queen",
            durationMs = 355_000L, album = "A Night At The Opera",
        )
        val merged = service.mergeTrack(shelf, fromPlaylist)
        assertEquals(355_000L, merged.durationMs)
        assertEquals("A Night At The Opera", merged.album)
        // A real duration already present always wins over a later parse.
        val kept = service.mergeTrack(fromPlaylist, shelf.copy(durationMs = 1L))
        assertEquals(355_000L, kept.durationMs)
    }

    companion object {
        private const val LIKED_FIXTURE = """
        {
          "contents": [
            {
              "musicResponsiveListItemRenderer": {
                "playlistItemData": { "videoId": "abc123" },
                "flexColumns": [
                  { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Song One" } ] } } },
                  { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [
                    { "text": "Artist One" }, { "text": " • " }, { "text": "3:45" }
                  ] } } }
                ],
                "thumbnail": { "musicThumbnailRenderer": { "thumbnail": { "thumbnails": [
                  { "url": "https://img/1.jpg", "width": 60 },
                  { "url": "https://img/2.jpg", "width": 120 }
                ] } } }
              }
            },
            {
              "musicResponsiveListItemRenderer": {
                "playlistItemData": { "videoId": "def456" },
                "flexColumns": [
                  { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Song Two" } ] } } },
                  { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [
                    { "text": "Artist Two" }, { "text": "3:10" }
                  ] } } }
                ]
              }
            },
            { "continuationItemRenderer": { "continuationEndpoint": {
              "continuationCommand": { "token": "CONTINUATION_TOKEN_1234567890" }
            } } }
          ],
          "header": { "musicAccountProfileRenderer": { "accountName": "Test User" } }
        }
        """

        private const val LIKED_DUPLICATE_FIXTURE = """
        {
          "contents": [ { "musicResponsiveListItemRenderer": {
            "playlistItemData": { "videoId": "abc123" },
            "flexColumns": [
              { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Song One" } ] } } },
              { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Artist One" } ] } } }
            ]
          } }, { "musicResponsiveListItemRenderer": {
            "playlistItemData": { "videoId": "abc123" },
            "flexColumns": [
              { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Song One (duplicate)" } ] } } },
              { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Artist One" } ] } } }
            ]
          } } ]
        }
        """

        private const val LIKED_PAGE_2_FIXTURE = """
        {
          "contents": [ { "musicResponsiveListItemRenderer": {
            "playlistItemData": { "videoId": "page2song" },
            "flexColumns": [
              { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Page Two Song" } ] } } },
              { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Artist" } ] } } }
            ]
          } } ]
        }
        """

        private const val RADIO_FIXTURE = """
        {
          "contents": { "playlistPanelRenderer": { "contents": [
            { "playlistPanelVideoRenderer": {
              "videoId": "r1",
              "title": { "runs": [ { "text": "Radio One" } ] },
              "longBylineText": { "runs": [ { "text": "Artist A" } ] },
              "lengthText": { "simpleText": "3:00" },
              "thumbnail": { "thumbnails": [ { "url": "https://img/r1.jpg", "width": 120 } ] }
            } },
            { "playlistPanelVideoRenderer": {
              "videoId": "r2",
              "title": { "runs": [ { "text": "Radio Two" } ] },
              "longBylineText": { "runs": [ { "text": "Artist B" } ] }
            } }
          ] } }
        }
        """

        private const val HOME_SHELVES_FIXTURE = """
        {
          "contents": [
            { "musicCarouselShelfRenderer": {
              "header": { "musicCarouselShelfBasicHeaderRenderer": { "title": { "runs": [ { "text": "Song mixes" } ] } } },
              "contents": [
                { "musicResponsiveListItemRenderer": {
                  "playlistItemData": { "videoId": "s1" },
                  "flexColumns": [
                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "One" } ] } } },
                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Artist" } ] } } }
                  ]
                } },
                { "musicResponsiveListItemRenderer": {
                  "playlistItemData": { "videoId": "s2" },
                  "flexColumns": [
                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Two" } ] } } },
                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Artist" } ] } } }
                  ]
                } }
              ]
            } },
            { "musicCarouselShelfRenderer": {
              "header": { "musicCarouselShelfBasicHeaderRenderer": { "title": { "runs": [ { "text": "Trending songs for you" } ] } } },
              "contents": [
                { "musicResponsiveListItemRenderer": {
                  "playlistItemData": { "videoId": "s3" },
                  "flexColumns": [
                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Three" } ] } } },
                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Artist" } ] } } }
                  ]
                } }
              ]
            } }
          ]
        }
        """

        private const val MIXED_FOR_YOU_FIXTURE = """
        {
          "contents": { "singleColumnBrowseResultsRenderer": { "tabs": [ { "tabRenderer": { "content": { "sectionListRenderer": { "contents": [
            { "gridRenderer": { "items": [
              {
                "musicTwoRowItemRenderer": {
                  "title": { "runs": [ { "text": "Liked Music" } ] },
                  "subtitle": { "runs": [ { "text": "Auto playlist" } ] },
                  "navigationEndpoint": { "browseEndpoint": { "browseId": "VLLM" } },
                  "thumbnailRenderer": { "musicThumbnailRenderer": { "thumbnail": { "thumbnails": [
                    { "url": "https://img/liked.jpg", "width": 120 }
                  ] } } }
                }
              },
              {
                "musicTwoRowItemRenderer": {
                  "title": { "runs": [ { "text": "My Supermix" } ] },
                  "subtitle": { "runs": [ { "text": "Drake" }, { "text": ", " }, { "text": "Silo" } ] },
                  "navigationEndpoint": { "browseEndpoint": { "browseId": "VLRDTMAK5uy_supermix" } },
                  "thumbnailRenderer": { "musicThumbnailRenderer": { "thumbnail": { "thumbnails": [
                    { "url": "https://music.youtube.com/image/mixart?r=abc", "width": 600 }
                  ] } } }
                }
              },
              {
                "musicTwoRowItemRenderer": {
                  "title": { "runs": [ { "text": "My Mix 1" } ] },
                  "subtitle": { "runs": [ { "text": "Artist C" } ] },
                  "navigationEndpoint": { "browseEndpoint": { "browseId": "VLRDTMAK5uy_mix1" } },
                  "thumbnailRenderer": { "musicThumbnailRenderer": { "thumbnail": { "thumbnails": [
                    { "url": "https://music.youtube.com/image/mixart?r=def", "width": 600 }
                  ] } } }
                }
              }
            ] } }
          ] } } } } ] } }
        }
        """

        private const val HOME_FIXTURE = """
        {
          "contents": [
            { "musicCarouselShelfRenderer": { "contents": [
              {
                "musicTwoRowItemRenderer": {
                  "title": { "runs": [ { "text": "Home Song" } ] },
                  "subtitle": { "runs": [ { "text": "Home Artist" }, { "text": " • " }, { "text": "2024" } ] },
                  "navigationEndpoint": { "watchEndpoint": { "videoId": "home1" } },
                  "thumbnailRenderer": { "musicThumbnailRenderer": { "thumbnail": { "thumbnails": [
                    { "url": "https://img/home.jpg", "width": 120 }
                  ] } } }
                }
              },
              {
                "musicTwoRowItemRenderer": {
                  "title": { "runs": [ { "text": "Some Album" } ] },
                  "subtitle": { "runs": [ { "text": "Album Artist" } ] },
                  "navigationEndpoint": { "browseEndpoint": { "browseId": "MPREb_album" } }
                }
              },
              {
                "musicTwoRowItemRenderer": {
                  "title": { "runs": [ { "text": "My Mix" } ] },
                  "subtitle": { "runs": [ { "text": "Mix" } ] },
                  "navigationEndpoint": { "browseEndpoint": { "browseId": "VLPLtestmix" } },
                  "thumbnailRenderer": { "musicThumbnailRenderer": { "thumbnail": { "thumbnails": [
                    { "url": "https://img/mix.jpg", "width": 120 }
                  ] } } }
                }
              }
            ] } },
            { "musicCarouselShelfRenderer": { "contents": [
              {
                "musicResponsiveListItemRenderer": {
                  "playlistItemData": { "videoId": "quick1" },
                  "flexColumns": [
                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Quick Pick" } ] } } },
                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [
                      { "text": "Quick Artist" }, { "text": "2:30" }
                    ] } } }
                  ]
                }
              }
            ] } }
          ],
          "header": { "musicAccountProfileRenderer": { "accountName": "Test User" } }
        }
        """
    }

    @Test
    fun `parseArtistAlbums ignores non-album carousels`() {
        val service = YouTubeAccountService()
        val body = """
            {"contents":[
              {"musicCarouselShelfRenderer":{
                "header":{"musicCarouselShelfBasicHeaderRenderer":{"title":{"runs":[{"text":"Albums"}]}}},
                "contents":[{"musicTwoRowItemRenderer":{
                  "title":{"runs":[{"text":"Real Album"}]},
                  "navigationEndpoint":{"browseEndpoint":{"browseId":"MPREb_real"}}}}]}},
              {"musicCarouselShelfRenderer":{
                "header":{"musicCarouselShelfBasicHeaderRenderer":{"title":{"runs":[{"text":"Fans might also like"}]}}},
                "contents":[{"musicTwoRowItemRenderer":{
                  "title":{"runs":[{"text":"Someone Else"}]},
                  "navigationEndpoint":{"browseEndpoint":{"browseId":"MPREb_other"}}}}]}}
            ]}
        """.trimIndent()
        val albums = service.parseArtistAlbums(body, limit = 10)
        assertEquals(listOf("MPREb_real"), albums.map { it.id })
    }

    @Test
    fun `parseTopSongsPlaylistId finds the top songs shelf endpoint`() {
        val service = YouTubeAccountService()
        val body = """
            {"contents":{"musicShelfRenderer":{
              "title":{"runs":[{"text":"Top songs"}]},
              "bottomEndpoint":{"browseEndpoint":{"browseId":"VLOLAK5uy_top"}}}}}
        """.trimIndent()
        assertEquals("VLOLAK5uy_top", service.parseTopSongsPlaylistId(body))
        assertNull(service.parseTopSongsPlaylistId("""{"contents":{}}"""))
    }

    @Test
    fun `parseTopSongsPlaylistIdRaw finds the shelf id without parsing`() {
        val service = YouTubeAccountService()
        // Title-run endpoint shape (real guest response).
        val withTitleEndpoint = """
            {"musicShelfRenderer":{"title":{"runs":[{"text":"Top songs",
              "navigationEndpoint":{"browseEndpoint":{"browseId":"VLOLAK5uy_top","params":"ggMCCAI="}}}]},
              "contents":[]}}
        """.trimIndent()
        assertEquals("VLOLAK5uy_top", service.parseTopSongsPlaylistIdRaw(withTitleEndpoint))
        // Bottom-endpoint-only shape (no endpoint on the title run).
        val withBottomEndpoint = """
            {"musicShelfRenderer":{"title":{"runs":[{"text":"Top songs"}]},
              "contents":[],"bottomEndpoint":{"browseEndpoint":{"browseId":"VLOLAK5uy_top"}}}}
        """.trimIndent()
        assertEquals("VLOLAK5uy_top", service.parseTopSongsPlaylistIdRaw(withBottomEndpoint))
        // Radio mixes are not the catalog playlist.
        val radio = """{"title":{"runs":[{"text":"Top songs",
            "navigationEndpoint":{"browseEndpoint":{"browseId":"VLRDCLAK5uy_mix"}}}]}}"""
        assertNull(service.parseTopSongsPlaylistIdRaw(radio))
        assertNull(service.parseTopSongsPlaylistIdRaw("""{"contents":{}}"""))
    }

    @Test
    fun `firstQualifyingArtistPage stops at a qualifying first candidate`() = runBlocking {
        val service = YouTubeAccountService()
        val fetched = mutableListOf<String>()
        val page = YouTubeAccountService.AccountArtistDetail(
            id = "UCfirst000000000000000",
            name = "First",
            subtitle = null,
            thumbnailUrl = null,
            tracks = listOf(YtmTrack(videoId = "song1")),
        )
        val result = service.firstQualifyingArtistPage(listOf(page.id, "UCsecond00000000000000")) { id ->
            fetched += id
            page
        }
        assertEquals(page, result)
        assertEquals(listOf(page.id), fetched, "decoy candidates must not be fetched")
    }

    @Test
    fun `firstQualifyingArtistPage falls through to later candidates in order`() = runBlocking {
        val service = YouTubeAccountService()
        val empty = YouTubeAccountService.AccountArtistDetail("UCempty000000000000000", "Empty", null, null, emptyList())
        val good = YouTubeAccountService.AccountArtistDetail(
            id = "UCgood0000000000000000", name = "Good", subtitle = null,
            thumbnailUrl = "https://img/portrait.jpg", tracks = emptyList(),
        )
        val result = service.firstQualifyingArtistPage(
            listOf(empty.id, "UCmid000000000000000000", good.id),
        ) { id ->
            when (id) {
                empty.id -> empty
                good.id -> good
                else -> null
            }
        }
        assertEquals(good, result)
        // None qualify: the first candidate's page stands.
        val fallback = service.firstQualifyingArtistPage(listOf(empty.id, "UCmid000000000000000000")) { id ->
            if (id == empty.id) empty else null
        }
        assertEquals(empty, fallback)
    }

    @Test
    fun `searchArtistIds tries the artists filter first and caches the resolve`() = runBlocking {
        val bodies = mutableListOf<String>()
        val filteredFixture = """
            {"contents":[{"musicResponsiveListItemRenderer":{
              "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Queen"}]}}}],
              "navigationEndpoint":{"browseEndpoint":{"browseId":"UCEPMVbUzImPl4p8k4LkGevA",
                "browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_ARTIST"}}}}}}]}
        """.trimIndent()
        val service = YouTubeAccountService(postJson = { _, body, _ ->
            bodies += body
            filteredFixture
        })
        YoutubeSession.cookie = "SID=abc; SAPISID=def"
        val ids = service.searchArtistIds("Queen")
        assertEquals(listOf("UCEPMVbUzImPl4p8k4LkGevA"), ids)
        assertEquals(1, bodies.size)
        assertTrue(bodies[0].contains(YTMusicService.ARTISTS_PARAMS), "first resolve must use the artists filter")
        // Second resolve of the same name is served from the resolve cache.
        assertEquals(ids, service.searchArtistIds("queen"))
        assertEquals(1, bodies.size)
    }

    @Test
    fun `searchArtistIds uses the search-row channel hint without a network search`() = runBlocking {
        var calls = 0
        val service = YouTubeAccountService(
            postJson = { _, _, _ -> calls++; "{}" },
            artistChannelHint = { name -> if (name.equals("Queen", ignoreCase = true)) "UCEPMVbUzImPl4p8k4LkGevA" else null },
        )
        YoutubeSession.cookie = "SID=abc; SAPISID=def"
        val ids = service.searchArtistIds("Queen")
        assertEquals(listOf("UCEPMVbUzImPl4p8k4LkGevA"), ids)
        assertEquals(0, calls, "the hint must skip the resolution search entirely")
        // An unhinted name still pays the filtered search.
        service.searchArtistIds("Nobody")
        assertEquals(2, calls, "filtered miss + general fallback")
    }

    @Test
    fun `searchArtistIds falls back to the general search when the filter is empty`() = runBlocking {
        val bodies = mutableListOf<String>()
        val generalFixture = """
            {"contents":[{"musicResponsiveListItemRenderer":{
              "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Queen"}]}}}],
              "navigationEndpoint":{"browseEndpoint":{"browseId":"UCEPMVbUzImPl4p8k4LkGevA",
                "browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_ARTIST"}}}}}}]}
        """.trimIndent()
        val service = YouTubeAccountService(postJson = { _, body, _ ->
            bodies += body
            if (body.contains(YTMusicService.ARTISTS_PARAMS)) "{}" else generalFixture
        })
        YoutubeSession.cookie = "SID=abc; SAPISID=def"
        val ids = service.searchArtistIds("Queen")
        assertEquals(listOf("UCEPMVbUzImPl4p8k4LkGevA"), ids)
        assertEquals(2, bodies.size)
        assertTrue(!bodies[1].contains("params"), "fallback must be the unfiltered search")
    }

    @Test
    fun `findAccountThumbnail takes the largest photo and resizes it`() {
        val service = YouTubeAccountService()
        val body = """
            {"actions":[{"accountPhoto":{"thumbnails":[
              {"url":"https://yt3.ggpht.com/a=s10","width":10},
              {"url":"https://yt3.ggpht.com/a=s16-c-k","width":16}]}}]}
        """.trimIndent()
        val url = service.findAccountThumbnail(kotlinx.serialization.json.Json.parseToJsonElement(body))
        assertEquals("https://yt3.ggpht.com/a=s160", url)
        assertNull(service.findAccountThumbnail(kotlinx.serialization.json.Json.parseToJsonElement("{}")))
    }

    @Test
    fun `headerThumbnail reads album and playlist header shapes`() {
        val service = YouTubeAccountService()
        val json = kotlinx.serialization.json.Json
        val album = """
            {"header":{"musicDetailHeaderRenderer":{
              "title":{"runs":[{"text":"Album"}]},
              "thumbnail":{"croppedSquareThumbnailRenderer":{"thumbnail":{"thumbnails":[
                {"url":"https://x/small","width":60},
                {"url":"https://x/big","width":544}]}}}}}}
        """.trimIndent()
        assertEquals("https://x/big", service.headerThumbnail(json.parseToJsonElement(album)))

        val playlist = """
            {"header":{"musicResponsiveHeaderRenderer":{
              "thumbnail":{"musicThumbnailRenderer":{"thumbnail":{"thumbnails":[
                {"url":"https://p/1","width":1}]}}}}}}
        """.trimIndent()
        assertEquals("https://p/1", service.headerThumbnail(json.parseToJsonElement(playlist)))
        assertNull(service.headerThumbnail(json.parseToJsonElement("""{"contents":{}}""")))
    }

    @Test
    fun `transient upstream answers retry but auth failures do not`() {
        val service = YouTubeAccountService()
        assertTrue(service.shouldRetryUpstream(429))
        assertTrue(service.shouldRetryUpstream(500))
        assertTrue(service.shouldRetryUpstream(503))
        assertTrue(service.shouldRetryUpstream(408))
        assertFalse(service.shouldRetryUpstream(400))
        assertFalse(service.shouldRetryUpstream(401))
        assertFalse(service.shouldRetryUpstream(403))
        assertFalse(service.shouldRetryUpstream(404))
    }

    @Test
    fun `upstream backoff grows exponentially and stays bounded`() {
        val service = YouTubeAccountService()
        assertTrue(service.upstreamBackoffMs(1) in 400..650)
        assertTrue(service.upstreamBackoffMs(2) in 800..1050)
        assertTrue(service.upstreamBackoffMs(3) in 1600..1850)
        assertTrue(service.upstreamBackoffMs(12) < 20_000)
    }

    // ---- performance architecture ---------------------------------------

    @Test
    fun `element overloads match the string parsers`() {
        val service = YouTubeAccountService()
        val albumsBody = """
            {"contents":[{"musicCarouselShelfRenderer":{
              "header":{"musicCarouselShelfBasicHeaderRenderer":{"title":{"runs":[{"text":"Albums"}]}}},
              "contents":[{"musicTwoRowItemRenderer":{
                "title":{"runs":[{"text":"Real Album"}]},
                "navigationEndpoint":{"browseEndpoint":{"browseId":"MPREb_real"}}}}]}}]}
        """.trimIndent()
        val root = kotlinx.serialization.json.Json.parseToJsonElement(albumsBody)
        assertEquals(
            service.parseArtistAlbums(albumsBody, limit = 10),
            service.parseArtistAlbums(root, limit = 10),
        )
        val topBody = """{"contents":{"musicShelfRenderer":{"title":{"runs":[{"text":"Top songs"}]},"bottomEndpoint":{"browseEndpoint":{"browseId":"VLOLAK5uy_top"}}}}}"""
        assertEquals(
            service.parseTopSongsPlaylistId(topBody),
            service.parseTopSongsPlaylistId(kotlinx.serialization.json.Json.parseToJsonElement(topBody)),
        )
        val likedBody = """
            {"contents":[{"musicResponsiveListItemRenderer":{
              "playlistItemData":{"videoId":"vid1"},
              "flexColumns":[
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Song"}]}}},
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Artist"},{"text":"3:00"}]}}}]}}]}
        """.trimIndent()
        assertEquals(
            service.parseLikedPage(likedBody, limit = 5),
            service.parseLikedPage(kotlinx.serialization.json.Json.parseToJsonElement(likedBody), limit = 5),
        )
    }

    @Test
    fun `artist page fetches top songs concurrently with continuation pages`() = runBlocking {
        val topSongsStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        var overlapped = false
        var calls = 0
        val service = YouTubeAccountService(postJson = { _, body, _ ->
            calls++
            when {
                body.contains("VLTOP123456789012345") -> {
                    topSongsStarted.complete(Unit)
                    """
                        {"contents":[{"musicResponsiveListItemRenderer":{
                          "playlistItemData":{"videoId":"topsong1"},
                          "flexColumns":[
                            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Top Song"}]}}},
                            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Artist"},{"text":"3:00"}]}}}]}}]}
                    """.trimIndent()
                }
                body.contains("CONTINUATION_TOKEN_abc") -> {
                    // A sequential implementation only starts the top-songs
                    // fetch AFTER this page returns - wait for it here and
                    // prove it is already in flight (or time out).
                    try {
                        kotlinx.coroutines.withTimeout(2_000) { topSongsStarted.await() }
                        overlapped = true
                    } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                        overlapped = false
                    }
                    """
                        {"contents":[{"musicResponsiveListItemRenderer":{
                          "playlistItemData":{"videoId":"page2song"},
                          "flexColumns":[
                            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Page Two"}]}}},
                            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Artist"},{"text":"2:00"}]}}}]}}]}
                    """.trimIndent()
                }
                else -> """
                    {"contents":[
                      {"musicShelfRenderer":{
                        "title":{"runs":[{"text":"Top songs"}]},
                        "bottomEndpoint":{"browseEndpoint":{"browseId":"VLTOP123456789012345"}},
                        "contents":[{"musicResponsiveListItemRenderer":{
                          "playlistItemData":{"videoId":"page1song"},
                          "flexColumns":[
                            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Page One"}]}}},
                            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Artist"},{"text":"4:00"}]}}}]}}]}}
                    ],
                    "continuation":"CONTINUATION_TOKEN_abc"}
                """.trimIndent()
            }
        })
        YoutubeSession.cookie = "SID=abc; SAPISID=def"
        val detail = service.artistPage("UCU6cE7pdJPc6DU2jSrKEsdQ", limit = 10)
        assertTrue(overlapped, "top-songs browse must overlap the continuation page")
        assertEquals(3, calls, "two artist pages + one top-songs playlist")
        assertEquals(
            setOf("page1song", "page2song", "topsong1"),
            detail?.tracks?.map { it.videoId }?.toSet(),
        )
    }

    @Test
    fun `home and shelves share one home browse, mixes use the mix page`() = runBlocking {
        var homeCalls = 0
        var mixCalls = 0
        val service = YouTubeAccountService(postJson = { _, body, _ ->
            if (body.contains("FEmusic_mixed_for_you")) mixCalls++ else homeCalls++
            HOME_FIXTURE
        })
        YoutubeSession.cookie = "SID=abc; SAPISID=def"
        service.homeFeed(limit = 5)
        service.mixes(limit = 5)
        service.homeShelves(limitShelves = 1, perShelf = 5)
        // Home and shelves still share one page; Mix has its own.
        assertEquals(1, homeCalls)
        assertEquals(1, mixCalls)
    }

    @Test
    fun `signed-in fallback fetches the account menu once`() = runBlocking {
        YoutubeSession.authUser = 0
        var calls = 0
        var menuCalls = 0
        val service = YouTubeAccountService(postJson = { url, _, _ ->
            calls++
            if (url.contains("account_menu")) {
                menuCalls++
                """{"multiPageMenuRenderer":{}}"""
            } else {
                "{}"
            }
        })
        YoutubeSession.cookie = "SID=abc; SAPISID=def"
        val status = service.validate(force = true)
        assertTrue(status.connected)
        assertEquals("Signed in, but YouTube refused the music library", status.error)
        // 4 Home candidates + liked probe + ONE menu fetch (was two).
        assertEquals(6, calls)
        assertEquals(1, menuCalls)
    }
}
