package com.wearsic.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The env-cookie gate in [YoutubeSession.init]: a usable env cookie wins,
 * a mangled one must yield null so the persisted cookie stays in effect
 * instead of being shadowed into a signed-out session.
 */
class YoutubeSessionEnvCookieTest {

    @Test
    fun `bare login header passes through`() {
        assertEquals(
            "SID=abc; SAPISID=def",
            YoutubeSession.usableEnvCookie("SID=abc; SAPISID=def"),
        )
    }

    @Test
    fun `JSON export is normalised to a header`() {
        val json = """[{"name":"SID","value":"abc","domain":".youtube.com"},""" +
            """{"name":"SAPISID","value":"def","domain":".youtube.com"}]"""
        val usable = YoutubeSession.usableEnvCookie(json)
        checkNotNull(usable)
        assertTrue(usable.contains("SID=abc"), usable)
        assertTrue(usable.contains("SAPISID=def"), usable)
    }

    @Test
    fun `semicolon-mangled JSON paste is rejected`() {
        // What an old CLI paste path produced by joining JSON lines with "; ".
        val mangled = """[; {"name": "SID", "value": "abc"}; ]; //"""
        assertNull(YoutubeSession.usableEnvCookie(mangled))
    }

    @Test
    fun `visitor-only bare header is accepted as-is`() {
        assertEquals(
            "VISITOR_INFO1_LIVE=xyz",
            YoutubeSession.usableEnvCookie("VISITOR_INFO1_LIVE=xyz"),
        )
    }

    @Test
    fun `header block with Cookie prefix is normalised`() {
        val usable = YoutubeSession.usableEnvCookie("Cookie: SID=abc; SAPISID=def")
        checkNotNull(usable)
        assertTrue(usable.contains("SID=abc"), usable)
    }
}
