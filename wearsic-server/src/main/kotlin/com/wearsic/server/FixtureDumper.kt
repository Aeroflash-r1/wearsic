package com.wearsic.server

import java.io.File
import java.util.concurrent.atomic.AtomicLong
import org.slf4j.LoggerFactory

/**
 * Opt-in capture of raw InnerTube responses as parser fixtures.
 *
 * Controlled by `WEARSIC_DUMP_FIXTURES=1` (off by default — see
 * docs/youtube-maintenance.md). When enabled, every real search/browse/
 * next/player response body is written under `WEARSIC_FIXTURE_DIR`
 * (default: `fixtures/raw` in the working directory) after scrubbing
 * credentials (cookies, SAPISIDHASH, visitor data) out of the text.
 * Dump failures are swallowed: capturing a fixture must never break
 * the request path it observes.
 */
internal object FixtureDumper {

    private val log = LoggerFactory.getLogger("fixture-dump")
    private val seq = AtomicLong(0)
    private val lock = Any()

    val enabled: Boolean get() = System.getenv("WEARSIC_DUMP_FIXTURES") == "1"

    val defaultDir: File
        get() = File(System.getenv("WEARSIC_FIXTURE_DIR")?.takeIf { it.isNotBlank() } ?: "fixtures/raw")

    /** Endpoint kind ("search", "browse", "next", …) from an InnerTube URL. */
    fun kindFromUrl(url: String): String {
        val path = url.substringAfter("/youtubei/v1/", url).substringBefore("?")
        val first = path.substringBefore("/")
        // account_menu is the one two-segment endpoint worth distinguishing.
        val kind = if (first == "account") path.substringAfter("/").substringBefore("/") else first
        return kind.ifBlank { "unknown" }
    }

    fun dump(kind: String, body: String) {
        if (!enabled) return
        dumpTo(defaultDir, kind, body)
    }

    internal fun dumpTo(dir: File, kind: String, body: String) {
        try {
            val safeKind = kind.replace(Regex("[^A-Za-z0-9._-]"), "_").take(40).ifBlank { "unknown" }
            val file = synchronized(lock) {
                dir.mkdirs()
                File(dir, "${System.currentTimeMillis()}-${seq.incrementAndGet()}-$safeKind.json")
            }
            file.writeText(scrub(body))
        } catch (e: Exception) {
            log.warn("fixture dump failed ({}): {}", kind, e.message)
        }
    }

    /**
     * Strip credentials that must never land in a committed fixture:
     * cookie/auth header lines, SAPISID-family cookie pairs and
     * SAPISIDHASH proofs, and InnerTube `visitorData` values (session
     * identifiers embedded in otherwise-public response JSON).
     */
    internal fun scrub(text: String): String {
        var out = Regex("\"visitorData\"\\s*:\\s*\"[^\"]*\"")
            .replace(text, "\"visitorData\":\"<redacted>\"")
        out = Regex("(?im)^(\\s*(?:cookie|authorization|set-cookie|proxy-authorization|x-goog-authuser)\\s*:).*$")
            .replace(out, "$1 <redacted>")
        out = Regex("(?i)\\b(SAPISIDHASH|SAPISID|APISID|SSID|HSID|SID)=[^;\\s\",}]+")
            .replace(out, "$1=<redacted>")
        out = Regex("(?i)SAPISIDHASH\\s+[A-Za-z0-9_./+=~-]+")
            .replace(out, "SAPISIDHASH <redacted>")
        return out
    }
}
