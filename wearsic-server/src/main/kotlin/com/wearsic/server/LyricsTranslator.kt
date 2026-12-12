package com.wearsic.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * Line-preserving lyrics translation for the watch's translate toggle.
 *
 * Strategy: translate chunks of consecutive non-blank lines joined with
 * "\n" (one provider round trip per ~1200 chars), then split back. If a
 * chunk comes back with a different line count (providers occasionally
 * merge/split lines), that chunk falls back to per-line translation so
 * the synced-line alignment the watch depends on can never drift.
 * Blank lines are structural and pass through untouched. Results are
 * cached (bounded) — a re-opened song never re-translates.
 *
 * The default transport tries Google Translate's lightweight `gtx` web
 * endpoint first (no API key; answers [[["translated",...],...]]), then
 * falls back to MyMemory when Google rate-limits the server's IP — both
 * are keyless best-effort services, and any failure degrades to the
 * watch keeping the original lyrics. [fetchTranslation] is the seam
 * tests inject.
 */
class LyricsTranslator(
    private val fetchTranslation: suspend (text: String, sourceLang: String, targetLang: String) -> String =
        { text, source, target ->
            try {
                googleTranslate(text, source, target)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // Failure shape only (status/IO error) — never the lyric text.
                log.warn("Google lyrics translation failed ({} -> {}): {}", source, target, e.message)
                myMemoryTranslate(text, source, target)
            }
        },
) {
    private val cache = BoundedCache<String, List<String>>(32)

    internal fun cacheHandles(): Map<String, CacheHandle> =
        mapOf("lyrics-translate" to cache.handle())

    /**
     * Translates [lines] into [targetLang]; output has the same size and
     * blank positions as the input. Throws [IllegalArgumentException] on
     * an unusable request (route maps it to 400) and [java.io.IOException]
     * when the provider cannot be reached (route maps it to 502).
     */
    suspend fun translate(
        lines: List<String>,
        sourceLang: String,
        targetLang: String,
    ): List<String> {
        val target = normalizeLang(targetLang)
            ?: throw IllegalArgumentException("Unsupported target language")
        val source = normalizeLang(sourceLang) ?: "auto"
        if (lines.size > MAX_LINES) throw IllegalArgumentException("Too many lines")
        if (lines.any { it.length > MAX_LINE_CHARS }) {
            throw IllegalArgumentException("Line too long")
        }
        if (source != "auto" && source == target) return lines

        val cacheKey = "$source->$target\n" + lines.joinToString("\n")
        cache.get(cacheKey)?.let { return it }

        // Chunk consecutive non-blank lines; blanks flush + pass through.
        val out = mutableListOf<String>()
        val chunk = mutableListOf<String>()
        suspend fun flushChunk() {
            if (chunk.isEmpty()) return
            out += translateChunk(chunk, source, target)
            chunk.clear()
        }
        for (line in lines) {
            if (line.isBlank()) {
                flushChunk()
                out += line
                continue
            }
            val joinedLen = chunk.sumOf { it.length + 1 } + line.length
            if (chunk.isNotEmpty() && (joinedLen > CHUNK_CHARS || chunk.size >= CHUNK_LINES)) {
                flushChunk()
            }
            chunk += line
        }
        flushChunk()
        check(out.size == lines.size) { "translation changed the line count" }
        cache.put(cacheKey, out)
        return out
    }

    private suspend fun translateChunk(
        chunk: List<String>,
        source: String,
        target: String,
    ): List<String> {
        // Already-English chunks (auto → en) pass through untouched: no
        // provider call, so an English song can never surface as a
        // translation FAILURE (429/414) — the watch shows its green
        // "already English" state instead.
        if (source == "auto" && target == "en" && looksLikeEnglish(chunk.joinToString("\n"))) {
            return chunk
        }
        val joined = chunk.joinToString("\n")
        val translated = try {
            fetchTranslation(joined, source, target)
        } catch (e: IOException) {
            // The provider rejected the chunk as a whole — the classic case
            // is MyMemory's HTTP 414 on long chunks (multi-byte scripts
            // percent-encode to ~9 chars per character, so a 1200-char
            // Tamil chunk becomes a ~10k URL). Shrink and retry below.
            null
        }
        if (translated != null) {
            val split = translated.trimEnd('\n').split("\n")
            if (split.size == chunk.size) return split
            // Provider merged/split lines: shrink and retry to keep alignment.
        }
        // Retry ladder: groups of 8 lines (short enough for URL-capped
        // providers, few enough calls to stay quick), then per-line. A
        // genuinely down provider still fails honestly at the last rung.
        if (chunk.size <= FALLBACK_GROUP_LINES) {
            return chunk.map { fetchTranslation(it, source, target).trimEnd('\n') }
        }
        return chunk.chunked(FALLBACK_GROUP_LINES).flatMap { group ->
            translateChunk(group, source, target)
        }
    }

    private fun normalizeLang(raw: String): String? {
        val cleaned = raw.trim().replace('_', '-').lowercase()
        if (!LANG_REGEX.matches(cleaned)) return null
        return cleaned
    }

    companion object {
        private val log = LoggerFactory.getLogger(LyricsTranslator::class.java)

        private const val MAX_LINES = 200
        private const val MAX_LINE_CHARS = 1000
        private const val CHUNK_CHARS = 1200
        private const val CHUNK_LINES = 40
        private const val FALLBACK_GROUP_LINES = 8
        private val LANG_REGEX = Regex("^[a-z]{2,3}(-[a-z0-9]{2,8})?$")

        private val http: HttpClient by lazy {
            HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .build()
        }

        private val json = Json { ignoreUnknownKeys = true }

        /** One Google `gtx` translation round trip for [text]. */
        internal suspend fun googleTranslate(text: String, sourceLang: String, targetLang: String): String {
            val query = "client=gtx&sl=${URLEncoder.encode(sourceLang, StandardCharsets.UTF_8)}" +
                "&tl=${URLEncoder.encode(targetLang, StandardCharsets.UTF_8)}" +
                "&dt=t&q=${URLEncoder.encode(text, StandardCharsets.UTF_8)}"
            val request = HttpRequest.newBuilder(URI.create("https://translate.googleapis.com/translate_a/single?$query"))
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:88.0) Gecko/20100101 Firefox/88.0")
                .GET()
                .build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() != 200) {
                throw java.io.IOException("Translation provider returned HTTP ${response.statusCode()}")
            }
            return parseGoogleResponse(response.body())
        }

        /** `[[["translated","original",...], ...], null, "en"]` → joined text. */
        internal fun parseGoogleResponse(body: String): String {
            val root = json.parseToJsonElement(body).jsonArray
            val segments = root.firstOrNull()?.jsonArray ?: return ""
            return segments.joinToString("") { segment ->
                segment.jsonArray.firstOrNull()?.jsonPrimitive?.content.orEmpty()
            }
        }

        /**
         * Best-effort source-language guess from the dominant non-Latin
         * script in [text] (Devanagari → "hi", Tamil → "ta", …). MyMemory
         * needs a concrete source — it rejects "auto" — while Google (the
         * primary) auto-detects including mixed-language chunks. Latin-only
         * text (Spanish, French, Portuguese…) yields null: no honest guess.
         */
        internal fun detectScriptLanguage(text: String): String? {
            val counts = mutableMapOf<String, Int>()
            for (ch in text) {
                val lang = when (ch.code) {
                    in 0x0900..0x097F -> "hi"
                    in 0x0980..0x09FF -> "bn"
                    in 0x0A00..0x0A7F -> "pa"
                    in 0x0A80..0x0AFF -> "gu"
                    in 0x0B80..0x0BFF -> "ta"
                    in 0x0C00..0x0C7F -> "te"
                    in 0x0C80..0x0CFF -> "kn"
                    in 0x0D00..0x0D7F -> "ml"
                    in 0x0600..0x06FF, in 0x0750..0x077F,
                    in 0xFB50..0xFDFF, in 0xFE70..0xFEFF -> "ar"
                    in 0x0590..0x05FF -> "he"
                    in 0x0370..0x03FF -> "el"
                    in 0x0400..0x04FF -> "ru"
                    in 0x3040..0x30FF -> "ja"
                    in 0xAC00..0xD7AF -> "ko"
                    in 0x4E00..0x9FFF -> "zh"
                    in 0x0E00..0x0E7F -> "th"
                    else -> null
                } ?: continue
                counts[lang] = (counts[lang] ?: 0) + 1
            }
            return counts.entries.maxByOrNull { it.value }
                ?.takeIf { it.value >= 2 }?.key
        }

        private val ENGLISH_STOPWORDS = setOf(
            "i", "you", "he", "she", "it", "we", "they", "me", "him", "her", "us", "them",
            "my", "your", "his", "its", "our", "their", "the", "a", "an", "and", "or", "but",
            "if", "then", "that", "this", "these", "those", "is", "am", "are", "was", "were",
            "be", "been", "have", "has", "had", "do", "does", "did", "will", "would", "can",
            "could", "should", "to", "of", "in", "on", "at", "for", "with", "without",
            "about", "into", "over", "after", "when", "where", "why", "how", "what", "who",
            "all", "just", "against", "from", "by", "as", "so", "now", "then", "there",
        )

        /**
         * Conservative "this text is already English" check for the auto→en
         * path: mostly Latin letters AND a solid density of English function
         * words. Mixed chunks fail the Latin-share test (their foreign lines
         * still go to the provider), and other Latin languages (Spanish,
         * Portuguese…) fail the stopword-density test.
         */
        internal fun looksLikeEnglish(text: String): Boolean {
            var letters = 0
            var latinLetters = 0
            for (ch in text) {
                if (!ch.isLetter()) continue
                letters++
                if (ch.code in 0x0061..0x007A || ch.code in 0x0041..0x005A ||
                    ch.code in 0x00C0..0x024F
                ) {
                    latinLetters++
                }
            }
            if (letters < 12 || latinLetters * 4 < letters * 3) return false
            val words = LatinWordRegex.findAll(text.lowercase()).map { it.value }.toList()
            if (words.size < 6) return false
            val hits = words.count { it in ENGLISH_STOPWORDS }
            return hits >= 4 && hits * 100 >= words.size * 12
        }

        private val LatinWordRegex = Regex("[a-z']+")

        /** MyMemory fallback round trip (`langpair=en|hi`). */
        internal suspend fun myMemoryTranslate(text: String, sourceLang: String, targetLang: String): String {
            // MyMemory rejects "auto" as a source language: resolve it from
            // the text's dominant script, or fail honestly (502 at the
            // route, originals stay on the watch) instead of guessing.
            val effectiveSource = if (sourceLang.equals("auto", ignoreCase = true)) {
                detectScriptLanguage(text)
                    ?: throw java.io.IOException("Translation fallback cannot detect the source language")
            } else {
                sourceLang
            }
            // The whole "src|dst" pair encoded as one value — a raw '|'
            // is illegal in a URI and used to blow up this fallback.
            val langpair = URLEncoder.encode("$effectiveSource|$targetLang", StandardCharsets.UTF_8)
            val query = "q=${URLEncoder.encode(text, StandardCharsets.UTF_8)}&langpair=$langpair"
            val request = HttpRequest.newBuilder(URI.create("https://api.mymemory.translated.net/get?$query"))
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:88.0) Gecko/20100101 Firefox/88.0")
                .GET()
                .build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() != 200) {
                throw java.io.IOException("Translation fallback returned HTTP ${response.statusCode()}")
            }
            val translated = parseMyMemoryResponse(response.body())
                ?: throw java.io.IOException("Translation fallback unavailable")
            return translated
        }

        /** MyMemory body → translated text, or null on quota/error payloads. */
        internal fun parseMyMemoryResponse(body: String): String? {
            val root = json.parseToJsonElement(body)
            val status = root.let { runCatching { it.jsonObject["responseStatus"]?.jsonPrimitive?.content }.getOrNull() }
            if (status != null && status != "200") return null
            val translated = root.jsonObject["responseData"]?.jsonObject?.get("translatedText")
                ?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
                ?: return null
            // Quota exhaustion arrives as a WARNING sentence in-band.
            if (translated.contains("MYMEMORY WARNING", ignoreCase = true)) return null
            return translated
        }
    }
}
