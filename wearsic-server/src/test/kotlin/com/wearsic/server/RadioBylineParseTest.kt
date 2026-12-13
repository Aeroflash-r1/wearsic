package com.wearsic.server

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Radio/mix byline parsing against a response shaped like real WEB_REMIX
 * `next` data: longBylineText runs are "Artist • Album" segments where the
 * bullet separators are their own runs and the album run links to a
 * MUSIC_PAGE_TYPE_ALBUM browse endpoint.
 */
class RadioBylineParseTest {

    @AfterTest
    fun clearSession() {
        YoutubeSession.cookie = null
    }

    private fun browseRun(text: String, browseId: String, pageType: String): String =
        """{"text":"$text","navigationEndpoint":{"browseEndpoint":{"browseId":"$browseId",""" +
            """"browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":""" +
            """{"pageType":"$pageType"}}}}}"""

    private val fixture = """
        {"contents":{"singleColumnMusicWatchNextResultsRenderer":{"tabbedResultsRenderer":{"tabs":[
          {"tabRenderer":{"content":{"musicQueueRenderer":{"content":{"playlistPanelVideoListRenderer":{"contents":[
            {"playlistPanelVideoRenderer":{
              "videoId":"songOne1234",
              "title":{"runs":[{"text":"Song One"}]},
              "longBylineText":{"runs":[
                ${browseRun("The Artist", "UC123artist", "MUSIC_PAGE_TYPE_ARTIST")},
                {"text":" • "},
                ${browseRun("The Album", "MPREalbum1", "MUSIC_PAGE_TYPE_ALBUM")}
              ]},
              "lengthText":{"runs":[{"text":"3:45"}]},
              "thumbnail":{"thumbnails":[{"url":"https://img/small.jpg","width":60},{"url":"https://img/big.jpg","width":544}]}
            }},
            {"playlistPanelVideoRenderer":{
              "videoId":"songTwo1234",
              "title":{"runs":[{"text":"Song Two"}]},
              "longBylineText":{"runs":[
                ${browseRun("Artist A", "UCaaa111", "MUSIC_PAGE_TYPE_ARTIST")},
                {"text":", "},
                ${browseRun("Artist B", "UCbbb222", "MUSIC_PAGE_TYPE_ARTIST")},
                {"text":" • "},
                ${browseRun("Second Album", "MPREalbum2", "MUSIC_PAGE_TYPE_ALBUM")}
              ]},
              "lengthText":{"simpleText":"2:05"}
            }},
            {"playlistPanelVideoRenderer":{
              "videoId":"songThree12",
              "title":{"runs":[{"text":"Song Three"}]},
              "longBylineText":{"runs":[{"text":"Solo Artist"}]},
              "lengthText":{}
            }}
          ]}}}}}}]}}}}
    """.trimIndent()

    @Test
    fun `byline splits artist and album at the first bullet`() {
        val tracks = YouTubeAccountService().parseRadioTracks(fixture, 10)
        assertEquals(listOf("songOne1234", "songTwo1234", "songThree12"), tracks.map { it.videoId })

        val one = tracks[0]
        assertEquals("The Artist", one.artist)
        assertEquals("The Album", one.album)
        assertEquals("UC123artist", one.artistId)
        assertEquals(225_000L, one.durationMs)
        assertEquals("https://img/big.jpg", one.thumbnailUrl)

        val two = tracks[1]
        assertEquals("Artist A, Artist B", two.artist)
        assertEquals("Second Album", two.album)
        assertEquals("UCaaa111", two.artistId)
        assertEquals(125_000L, two.durationMs)

        val three = tracks[2]
        assertEquals("Solo Artist", three.artist)
        assertNull(three.album)
        assertNull(three.artistId)
        assertNull(three.durationMs)

        // The historical bug: bullet separators leaked into the artist.
        assertTrue(tracks.none { it.artist.orEmpty().contains("•") })
    }

    private fun radioRow(videoId: String, title: String, artist: String): String =
        """{"playlistPanelVideoRenderer":{"videoId":"$videoId","title":{"runs":[{"text":"$title"}]},""" +
            """"longBylineText":{"runs":[{"text":"$artist"}]},"lengthText":{"simpleText":"3:00"}}}"""

    private val pageOne = """
        {"contents":{"playlistPanelRenderer":{"contents":[
          ${radioRow("p1song1", "One", "Artist A")},
          ${radioRow("p1song2", "Two", "Artist B")},
          {"continuationItemRenderer":{"trigger":"CONTINUATION_TRIGGER_ON_ITEM_SEEN","continuationEndpoint":{"continuationCommand":{"token":"tokPage2Token"}}}}
        ]}}}
    """.trimIndent()

    private val pageTwo = """
        {"contents":{"playlistPanelRenderer":{"contents":[
          ${radioRow("p2dup22", "Two", "Artist B")},
          ${radioRow("p2song3", "Three", "Artist C")},
          ${radioRow("p2song4", "Four", "Artist D")}
        ]}}}
    """.trimIndent()

    @Test
    fun `radio follows continuation to reach limit and dedupes across pages`() {
        YoutubeSession.cookie = "SID=test"
        val requests = mutableListOf<String>()
        val service = YouTubeAccountService(postJson = { _, body, _ ->
            requests += body
            if (body.contains("tokPage2Token")) pageTwo else pageOne
        })
        val tracks = runBlocking { service.mixTracks("RDAMVMtest", 4) }
        assertEquals(listOf("p1song1", "p1song2", "p2song3", "p2song4"), tracks.map { it.videoId })
        assertEquals(2, requests.size)
        assertTrue(requests[0].contains("RDAMVMtest"))
        assertTrue(requests[1].contains("tokPage2Token"))
    }

    @Test
    fun `radio returns the first page when the continuation request fails`() {
        YoutubeSession.cookie = "SID=test"
        val requests = mutableListOf<String>()
        val service = YouTubeAccountService(postJson = { _, body, _ ->
            requests += body
            if (requests.size == 1) pageOne else throw java.io.IOException("page two boom")
        })
        val tracks = runBlocking { service.mixTracks("RDAMVMtest", 25) }
        // The mix must NOT come back empty (or throw) just because page 2 failed.
        assertEquals(listOf("p1song1", "p1song2"), tracks.map { it.videoId })
        assertEquals(2, requests.size)
    }

    @Test
    fun `radio stops after the first page when no continuation token is present`() {
        YoutubeSession.cookie = "SID=test"
        val requests = mutableListOf<String>()
        val service = YouTubeAccountService(postJson = { _, body, _ ->
            requests += body
            pageTwo
        })
        val tracks = runBlocking { service.mixTracks("RDAMVMtest", 25) }
        assertEquals(listOf("p2dup22", "p2song3", "p2song4"), tracks.map { it.videoId })
        assertEquals(1, requests.size)
    }
}
