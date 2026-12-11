package com.wearsic.server

import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ExtractionException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pins the mode-flip classification: a second full `fetchPage()` (6-28s on
 * a phone CPU) is only worth burning when the failure looks like a
 * client-mode mismatch. Network/login/content-state failures answer
 * identically under the other client identity.
 */
class ExtractionFallbackTest {

    private val gateway = YoutubeGateway()

    @Test
    fun `empty result with no exception is a mode mismatch`() {
        with(gateway) { assertTrue(isModeMismatchFailure(null)) }
    }

    @Test
    fun `generic extraction failure flips`() {
        with(gateway) {
            assertTrue(isModeMismatchFailure(ExtractionException("no streams found")))
            assertTrue(isModeMismatchFailure(RuntimeException("unexpected page shape")))
        }
    }

    @Test
    fun `network failures never flip`() {
        with(gateway) {
            assertFalse(isModeMismatchFailure(IOException("timed out")))
            assertFalse(
                isModeMismatchFailure(ExtractionException("fetch failed", IOException("socket closed"))),
            )
            assertFalse(isModeMismatchFailure(RuntimeException("wrap", IOException("dns"))))
        }
    }

    @Test
    fun `content state failures never flip`() {
        with(gateway) {
            assertFalse(isModeMismatchFailure(ContentNotAvailableException("gone")))
            assertFalse(isModeMismatchFailure(PrivateContentException("private")))
        }
    }

    @Test
    fun `login and bot wall answers never flip`() {
        with(gateway) {
            assertFalse(isModeMismatchFailure(ExtractionException("Login required")))
            assertFalse(isModeMismatchFailure(ExtractionException("Sign in to confirm you're not a bot")))
            assertFalse(isModeMismatchFailure(ExtractionException("This video is unavailable")))
        }
    }

    @Test
    fun `default target bitrate is 128 without the env override`() {
        // CI never sets WEARSIC_AUDIO_BITRATE; the documented default rules.
        assertEquals(128, YoutubeGateway.defaultTargetBitrateKbps())
    }
}
