package com.wearsic.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
        val joined = chunk.joinToString("\n")
        val translated = fetchTranslation(joined, source, target)
        val split = translated.trimEnd('\n').split("\n")
        if (split.size == chunk.size) return split
        // Provider merged/split lines: per-line fallback keeps alignment.
        return chunk.map { fetchTranslation(it, source, target).trimEnd('\n') }
    }

    private fun normalizeLang(raw: String): String? {
        val cleaned = raw.trim().replace('_', '-').lowercase()
        if (!LANG_REGEX.matches(cleaned)) return null
        return cleaned
    }

    companion object {
        private const val MAX_LINES = 200
        private const val MAX_LINE_CHARS = 1000
        private const val CHUNK_CHARS = 1200
        private const val CHUNK_LINES = 40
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

        /** MyMemory fallback round trip (`langpair=en|hi`). */
        internal suspend fun myMemoryTranslate(text: String, sourceLang: String, targetLang: String): String {
            val langpair = "${URLEncoder.encode(sourceLang, StandardCharsets.UTF_8)}|${URLEncoder.encode(targetLang, StandardCharsets.UTF_8)}"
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
