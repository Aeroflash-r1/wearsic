package com.wearsic.server

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.roundToLong

/** One stored loudness measurement (see Database.loudness_measurements). */
data class LoudnessEntry(
    val integratedLufs: Double,
    val truePeakDb: Double,
    val gainDb: Double,
    val measuredAtMillis: Long,
)

/** One raw measurement before gain maths: integrated loudness + true peak. */
data class LoudnessMeasurement(
    val integratedLufs: Double,
    val truePeakDb: Double,
) {
    /**
     * Gain (dB) landing the track on [LoudnessAnalyzer.TARGET_LUFS] without
     * pushing true peak over the ceiling, clamped to a sane ±window so a
     * pathological measurement can never blast or bury the output.
     */
    fun gainDb(
        targetLufs: Double = LoudnessAnalyzer.TARGET_LUFS,
        ceilingDbTp: Double = LoudnessAnalyzer.CEILING_DBTP,
    ): Double {
        val wanted = (targetLufs - integratedLufs).coerceIn(-24.0, 8.0)
        val ceilingLimited = min(wanted, ceilingDbTp - truePeakDb)
        return (ceilingLimited * 10).roundToLong() / 10.0
    }
}

/**
 * EBU R128 measurement via ffmpeg's `loudnorm` analysis (BS.1770 gated
 * integrated loudness + true peak). Runs on the server phone in the
 * background — first a capped read (3 min of audio is representative for
 * pop-length tracks and bounds the CPU), then cached forever in SQLite.
 *
 * Target −14 LUFS is the streaming normalization target (YouTube/Spotify
 * mains practice); broadcast −23 LUFS would be far too quiet on a watch
 * speaker. The −1.5 dBTP ceiling leaves headroom for the watch-side EQ.
 */
class LoudnessAnalyzer(
    /** Seam for tests: input → ffmpeg stderr text. */
    private val runFfmpeg: (input: String) -> String = { input -> ffmpegLoudnorm(input) },
) {
    /** Measures [input] (local file path or https URL). Null when unparseable. */
    suspend fun measure(input: String): LoudnessMeasurement? = withContext(Dispatchers.IO) {
        try {
            parseLoudnormOutput(runFfmpeg(input))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val TARGET_LUFS = -14.0
        const val CEILING_DBTP = -1.5
        private const val ANALYSIS_SECONDS = 180
        private const val ANALYSIS_TIMEOUT_SECONDS = 150L

        /** ffmpeg loudnorm JSON block (`"input_i" : "-14.23"`, ...) → measurement. */
        internal fun parseLoudnormOutput(stderr: String): LoudnessMeasurement? {
            // The stats block is printed last; take its numbers when present.
            val integrated = Regex(""""input_i"\s*:\s*"(-?[\d.]+)"""")
                .findAll(stderr).lastOrNull()?.groupValues?.get(1)?.toDoubleOrNull()
                ?: return null
            val truePeak = Regex(""""input_tp"\s*:\s*"(-?[\d.]+)"""")
                .findAll(stderr).lastOrNull()?.groupValues?.get(1)?.toDoubleOrNull()
                ?: return null
            // "-inf" (silence) parses as -Infinity via toDoubleOrNull? No —
            // guard explicitly so a silent excerpt never becomes a huge gain.
            if (!integrated.isFinite() || !truePeak.isFinite()) return null
            return LoudnessMeasurement(integratedLufs = integrated, truePeakDb = truePeak)
        }

        /** One capped loudnorm analysis pass; returns combined ffmpeg output. */
        internal fun ffmpegLoudnorm(input: String): String {
            val process = ProcessBuilder(
                "ffmpeg", "-hide_banner", "-nostdin",
                // Only network/file protocols are allowed: a redirect to an
                // unexpected protocol cannot make ffmpeg open local devices.
                "-protocol_whitelist", "file,http,https,tcp,tls,crypto",
                "-t", ANALYSIS_SECONDS.toString(),
                "-i", input,
                "-vn",
                "-af", "loudnorm=I=$TARGET_LUFS:TP=$CEILING_DBTP:LRA=11:print_format=json",
                "-f", "null", "-",
            ).redirectErrorStream(true).start()
            // Drain the output on a separate thread: reading it synchronously
            // before waitFor() blocked forever when a stalled CDN socket kept
            // ffmpeg alive, bypassing the timeout below.
            val output = StringBuilder()
            val reader = Thread({
                try {
                    process.inputStream.bufferedReader().use { reader ->
                        val text = reader.readText()
                        synchronized(output) { output.append(text) }
                    }
                } catch (_: Exception) {
                    // Process killed on timeout: whatever was read is enough.
                }
            }, "loudnorm-stderr").apply {
                isDaemon = true
                start()
            }
            if (!process.waitFor(ANALYSIS_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                // Reap the killed process so it never stays a zombie, and give
                // the reader thread a moment to reach EOF.
                runCatching { process.waitFor(5, TimeUnit.SECONDS) }
                runCatching { reader.join(2000) }
                throw java.io.IOException("loudnorm analysis timed out")
            }
            runCatching { reader.join(5000) }
            return synchronized(output) { output.toString() }
        }
    }
}
