package com.wearsic.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Radio/mix byline parsing against a response shaped like real WEB_REMIX
 * `next` data: longBylineText runs are "Artist • Album" segments where the
 * bullet separators are their own runs and the album run links to a
 * MUSIC_PAGE_TYPE_ALBUM browse endpoint.
 */
class RadioBylineParseTest {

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
}
