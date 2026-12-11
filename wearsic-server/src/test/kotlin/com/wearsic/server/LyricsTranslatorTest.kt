package com.wearsic.server

import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LyricsTranslatorTest {

    /** Deterministic fake provider: prefixes every line with the target. */
    private fun fakeTranslator(calls: AtomicInteger, corruptChunks: Boolean = false) =
        LyricsTranslator { text, _, target ->
            calls.incrementAndGet()
            if (corruptChunks && text.contains("\n")) {
                // Provider merges lines into one: line count changes.
                text.replace("\n", " ")
            } else {
                text.lines().joinToString("\n") { "[$target]$it" }
            }
        }

    @Test
    fun `translation preserves line count order and blanks`() = runBlocking {
        val calls = AtomicInteger()
        val translator = fakeTranslator(calls)
        val lines = listOf("Bohemian Rhapsody", "", "Mama, just killed a man")
        assertEquals(
            listOf("[hi]Bohemian Rhapsody", "", "[hi]Mama, just killed a man"),
            translator.translate(lines, "en", "hi"),
        )
    }

    @Test
    fun `chunk line-count mismatch falls back to per-line translation`() = runBlocking {
        val calls = AtomicInteger()
        val translator = fakeTranslator(calls, corruptChunks = true)
        val lines = listOf("One", "Two", "Three")
        // The corrupt chunk costs 1 call, then 3 per-line calls recover it.
        // (Per-line fakes don't corrupt: single-line text has no newline.)
        assertEquals(listOf("[es]One", "[es]Two", "[es]Three"), translator.translate(lines, "en", "es"))
        assertEquals(4, calls.get())
    }

    @Test
    fun `same source and target short-circuits without provider calls`() = runBlocking {
        val calls = AtomicInteger()
        val translator = fakeTranslator(calls)
        val lines = listOf("Hello")
        assertEquals(lines, translator.translate(lines, "en", "en"))
        assertEquals(0, calls.get())
    }

    @Test
    fun `results are cached per language`() = runBlocking {
        val calls = AtomicInteger()
        val translator = fakeTranslator(calls)
        translator.translate(listOf("Hello"), "en", "ta")
        translator.translate(listOf("Hello"), "en", "ta")
        assertEquals(1, calls.get())
        translator.translate(listOf("Hello"), "en", "fr")
        assertEquals(2, calls.get())
    }

    @Test
    fun `invalid language and oversized requests are rejected`() {
        val translator = fakeTranslator(AtomicInteger())
        assertFailsWith<IllegalArgumentException> {
            runBlocking { translator.translate(listOf("x"), "en", "not a lang!") }
        }
        assertFailsWith<IllegalArgumentException> {
            runBlocking { translator.translate(List(201) { "x" }, "en", "hi") }
        }
    }

    @Test
    fun `mymemory response parses and quota warnings are rejected`() {
        val ok = """{"responseData":{"translatedText":"नमस्ते दुनिया","match":1},"responseStatus":200}"""
        assertEquals("नमस्ते दुनिया", LyricsTranslator.parseMyMemoryResponse(ok))
        val quota = """{"responseData":{"translatedText":"MYMEMORY WARNING: YOU USED ALL AVAILABLE FREE TRANSLATIONS","match":1},"responseStatus":429}"""
        assertEquals(null, LyricsTranslator.parseMyMemoryResponse(quota))
    }

    @Test
    fun `google response segments join into the translation`() {
        val body = """[[["Bonjour ","Hello ",null,null,1],["le monde","the world",null,null,1]],null,"en"]"""
        assertEquals("Bonjour le monde", LyricsTranslator.parseGoogleResponse(body))
        assertEquals("", LyricsTranslator.parseGoogleResponse("[]"))
    }
}
