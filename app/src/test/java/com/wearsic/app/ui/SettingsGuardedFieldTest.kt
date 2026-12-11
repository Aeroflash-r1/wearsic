package com.wearsic.app.ui

import com.wearsic.app.ui.screens.guardedFieldShouldAdopt
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the adoption rule behind the "tapping a server profile doesn't fill
 * the URL field" bug: external values land only while unfocused with no
 * save in flight (or when the emission is that save). The profile tap now
 * clears focus + pending before applying, so adoption is allowed.
 */
class SettingsGuardedFieldTest {

    @Test
    fun `unfocused with no save in flight adopts any external value`() {
        assertTrue(guardedFieldShouldAdopt(null, "https://new.example", focused = false))
    }

    @Test
    fun `focused field never adopts (mid-typing protection)`() {
        assertFalse(guardedFieldShouldAdopt(null, "https://new.example", focused = true))
        assertFalse(guardedFieldShouldAdopt("https://new.example", "https://new.example", focused = true))
    }

    @Test
    fun `a different in-flight save blocks adoption until it lands`() {
        assertFalse(guardedFieldShouldAdopt("https://mine.example", "https://stale.example", focused = false))
        assertTrue(guardedFieldShouldAdopt("https://mine.example", "https://mine.example", focused = false))
    }
}
