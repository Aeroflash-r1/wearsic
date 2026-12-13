package com.wearsic.server

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FixtureDumperTest {

    @Test
    fun `disabled unless WEARSIC_DUMP_FIXTURES is 1`() {
        // The test environment does not set the flag.
        assertFalse(FixtureDumper.enabled)
    }

    @Test
    fun `kind comes from the InnerTube endpoint segment`() {
        assertEquals("search", FixtureDumper.kindFromUrl("https://music.youtube.com/youtubei/v1/search?alt=json&key=x"))
        assertEquals("browse", FixtureDumper.kindFromUrl("https://music.youtube.com/youtubei/v1/browse?alt=json"))
        assertEquals("next", FixtureDumper.kindFromUrl("https://music.youtube.com/youtubei/v1/next?alt=json"))
        assertEquals("account_menu", FixtureDumper.kindFromUrl("https://music.youtube.com/youtubei/v1/account/account_menu"))
    }

    @Test
    fun `scrub strips cookies, auth proofs and visitor data`() {
        val raw = """
            Cookie: SID=aaa; SAPISID=bbb; HSID=ccc
            Authorization: SAPISIDHASH 0123456789abcdef_0123456789abcdef0123456789ab
            X-Goog-AuthUser: 0
            {"responseContext":{"visitorData":"Cgtabc123proof"},"contents":{"ok":true}}
        """.trimIndent()
        val cleaned = FixtureDumper.scrub(raw)
        assertFalse(cleaned.contains("aaa"), "cookie SID value leaked")
        assertFalse(cleaned.contains("bbb"), "SAPISID value leaked")
        assertFalse(cleaned.contains("ccc"), "HSID value leaked")
        assertFalse(cleaned.contains("0123456789abcdef"), "SAPISIDHASH proof leaked")
        assertFalse(cleaned.contains("Cgtabc123proof"), "visitorData leaked")
        assertTrue(cleaned.contains("<redacted>"))
        assertTrue(cleaned.contains("\"ok\":true"), "non-secret payload must survive scrubbing")
    }

    @Test
    fun `dumpTo writes a scrubbed fixture file`() {
        val dir = Files.createTempDirectory("fixture-dump-test").toFile()
        try {
            FixtureDumper.dumpTo(dir, "search", """{"visitorData":"secret-id","x":1}""")
            val files = dir.listFiles().orEmpty().toList()
            assertEquals(1, files.size)
            assertTrue(files[0].name.endsWith("-search.json"))
            val written = files[0].readText()
            assertFalse(written.contains("secret-id"))
            assertTrue(written.contains("<redacted>"))
            assertTrue(written.contains("\"x\":1"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
