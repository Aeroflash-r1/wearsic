package com.wearsic.server

import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LyricsTranslatorTest {

    /** Deterministic fake provider: prefixes every line with the target. */
    private fun fakeTranslator(
        calls: AtomicInteger,
        corruptChunks: Boolean = false,
        failChunks: Boolean = false,
    ) =
        LyricsTranslator { text, _, target ->
            calls.incrementAndGet()
            if (failChunks && text.contains("\n")) {
                // Provider rejects multi-line chunks wholesale (the real
                // MyMemory HTTP 414 on long percent-encoded requests).
                throw java.io.IOException("HTTP 414")
            } else if (corruptChunks && text.contains("\n")) {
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
    fun `chunk-level provider failure falls back to per-line translation`() = runBlocking {
        val calls = AtomicInteger()
        val translator = fakeTranslator(calls, failChunks = true)
        // The rejected chunk costs 1 call, then 3 short per-line calls —
        // each small enough for providers that cap request URL length.
        assertEquals(
            listOf("[en]Line one", "[en]Line two", "[en]Line three"),
            translator.translate(listOf("Line one", "Line two", "Line three"), "auto", "en"),
        )
        assertEquals(4, calls.get())
    }

    @Test
    fun `large rejected chunks retry in groups before per-line calls`() = runBlocking {
        val calls = AtomicInteger()
        val translator = fakeTranslator(calls, failChunks = true)
        val lines = (1..20).map { "Line $it" }
        val translated = translator.translate(lines, "auto", "en")
        assertEquals(lines.map { "[en]$it" }, translated)
        // 1 whole-chunk attempt + 3 group attempts (8/8/4) + 20 per-line.
        assertEquals(24, calls.get())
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
    fun `english detection accepts english and rejects other latin scripts`() {
        assertEquals(
            true,
            LyricsTranslator.looksLikeEnglish(
                "Mama, just killed a man, put a gun against his head, pulled my trigger, now he's dead"
            ),
        )
        // Spanish: Latin script, but almost no English function words.
        assertEquals(
            false,
            LyricsTranslator.looksLikeEnglish(
                "Yo te amo con todo mi corazón, tú eres mi vida y mi razón de estar aquí, siempre junto a ti"
            ),
        )
        // Tanglish (Tamil in Latin script): Latin letters, no English grammar.
        assertEquals(
            false,
            LyricsTranslator.looksLikeEnglish(
                "Veral bata hundred thought'u, Ava Vacha vayavetu, poi solla theriyathu enakku oru paattu"
            ),
        )
        // Mixed English + Hindi: foreign-script share keeps it translatable.
        assertEquals(
            false,
            LyricsTranslator.looksLikeEnglish("I love you forever\nमुझे तुमसे प्यार है मेरी जान"),
        )
    }

    @Test
    fun `already-english lyrics short-circuit without provider calls`() = runBlocking {
        val calls = AtomicInteger()
        val translator = fakeTranslator(calls)
        val lines = listOf(
            "Mama, just killed a man",
            "Put a gun against his head",
            "Pulled my trigger, now he's dead",
        )
        // auto → en on English text: returned untouched, provider never called
        // (so provider throttling can never make English lyrics "fail").
        assertEquals(lines, translator.translate(lines, "auto", "en"))
        assertEquals(0, calls.get())
    }

    @Test
    fun `script detection resolves auto source for the fallback`() {
        // Mixed English + Hindi: dominant non-Latin script wins.
        assertEquals("hi", LyricsTranslator.detectScriptLanguage("Mama, just killed a man\nमुझे तुमसे प्यार है"))
        assertEquals("ta", LyricsTranslator.detectScriptLanguage("வணக்கம் உலகம்"))
        assertEquals("ja", LyricsTranslator.detectScriptLanguage("こんにちは世界"))
        // Latin-only text has no honest script guess (MyMemory rejects
        // "auto", so the fallback must decline rather than guess).
        assertEquals(null, LyricsTranslator.detectScriptLanguage("Hola mundo, esto es una prueba"))
        assertEquals(null, LyricsTranslator.detectScriptLanguage("Just English lyrics here"))
    }

    @Test
    fun `ai translation is preferred over literal mt when configured`() = runBlocking {
        val mtCalls = AtomicInteger()
        val translator = LyricsTranslator(
            aiTranslate = { lines, _, _ -> lines.map { "NATURAL: $it" } },
            fetchTranslation = { text, _, target ->
                mtCalls.incrementAndGet()
                text.lines().joinToString("\n") { "[$target]$it" }
            },
        )
        assertEquals(
            listOf("NATURAL: Hello", "NATURAL: World"),
            translator.translate(listOf("Hello", "World"), "en", "hi"),
        )
        assertEquals(0, mtCalls.get(), "MT must not run when the AI pass succeeded")
    }

    @Test
    fun `ai wrong line count or failure falls back to mt`() = runBlocking {
        fun mtFake(calls: AtomicInteger): suspend (String, String, String) -> String = { text, _, target ->
            calls.incrementAndGet()
            text.lines().joinToString("\n") { "[$target]$it" }
        }
        val badCountCalls = AtomicInteger()
        val badCount = LyricsTranslator(
            aiTranslate = { _, _, _ -> listOf("only one") },
            fetchTranslation = mtFake(badCountCalls),
        )
        assertEquals(
            listOf("[es]One", "[es]Two"),
            badCount.translate(listOf("One", "Two"), "en", "es"),
        )
        assertEquals(1, badCountCalls.get())

        val throwingCalls = AtomicInteger()
        val throwing = LyricsTranslator(
            aiTranslate = { _, _, _ -> throw java.io.IOException("ai down") },
            fetchTranslation = mtFake(throwingCalls),
        )
        assertEquals(
            listOf("[es]One", "[es]Two"),
            throwing.translate(listOf("One", "Two"), "en", "es"),
        )
        assertEquals(1, throwingCalls.get())
    }

    @Test
    fun `numbered ai replies parse only on exact count`() {
        assertEquals(
            listOf("Uno", "Dos", "Tres"),
            LyricsTranslator.parseNumberedTranslation("1. Uno\n2) Dos\nsome prose\n3. Tres", 3),
        )
        assertEquals(null, LyricsTranslator.parseNumberedTranslation("1. Uno\n2. Dos", 3))
        assertEquals(null, LyricsTranslator.parseNumberedTranslation("no numbers here", 1))
    }

    @Test
    fun `google response segments join into the translation`() {
        val body = """[[["Bonjour ","Hello ",null,null,1],["le monde","the world",null,null,1]],null,"en"]"""
        assertEquals("Bonjour le monde", LyricsTranslator.parseGoogleResponse(body))
        assertEquals("", LyricsTranslator.parseGoogleResponse("[]"))
    }
}
