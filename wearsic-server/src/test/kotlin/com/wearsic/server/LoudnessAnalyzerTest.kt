package com.wearsic.server

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoudnessAnalyzerTest {

    @Test
    fun `loudnorm json block parses integrated loudness and true peak`() {
        val stderr = """
            [Parsed_loudnorm_0 @ 0x1234]
            {
                "input_i" : "-17.31",
                "input_tp" : "-3.42",
                "input_lra" : "7.20",
                "input_thresh" : "-27.85",
                "output_i" : "-14.05",
                "output_tp" : "-1.50",
                "output_lra" : "6.90",
                "target_offset" : "0.26"
            }
        """.trimIndent()
        val m = LoudnessAnalyzer.parseLoudnormOutput(stderr)
        assertEquals(-17.31, m?.integratedLufs)
        assertEquals(-3.42, m?.truePeakDb)
    }

    @Test
    fun `gain lands on target but respects the true-peak ceiling`() {
        // Quiet track: wants +3.3 dB to reach -14; peak allows +1.6 only.
        val quiet = LoudnessMeasurement(integratedLufs = -17.3, truePeakDb = -3.1)
        assertEquals(1.6, quiet.gainDb())
        // Loud track: pulls down freely, ceiling never binds downward.
        val loud = LoudnessMeasurement(integratedLufs = -7.0, truePeakDb = -0.8)
        assertEquals(-7.0, loud.gainDb())
        // Pathological dynamic range clamps into the sane window.
        val extreme = LoudnessMeasurement(integratedLufs = -40.0, truePeakDb = -20.0)
        assertEquals(8.0, extreme.gainDb())
        val clipped = LoudnessMeasurement(integratedLufs = -16.0, truePeakDb = 0.0)
        assertEquals(-1.5, clipped.gainDb())
    }

    @Test
    fun `unparseable and silent outputs measure as null`() {
        assertNull(LoudnessAnalyzer.parseLoudnormOutput("no stats here"))
        assertNull(LoudnessAnalyzer.parseLoudnormOutput("""{"input_i" : "-inf", "input_tp" : "-inf"}"""))
    }

    @Test
    fun `measure uses the injected runner and the database round-trips`() = runBlocking {
        val analyzer = LoudnessAnalyzer { """{"input_i" : "-11.20", "input_tp" : "-2.00"}""" }
        val measured = analyzer.measure("https://example.invalid/track.m4a")
        assertEquals(-11.2, measured?.integratedLufs)

        val dbFile = Files.createTempFile("wearsic-loudness-test", ".db").toFile().apply { deleteOnExit() }
        val db = Database(dbFile.absolutePath)
        db.putLoudness(
            "dQw4w9WgXcQ",
            LoudnessEntry(
                integratedLufs = measured!!.integratedLufs,
                truePeakDb = measured.truePeakDb,
                gainDb = measured.gainDb(),
                measuredAtMillis = 123L,
            ),
        )
        val stored = db.getLoudness("dQw4w9WgXcQ")
        assertEquals(-11.2, stored?.integratedLufs)
        assertEquals(-2.8, stored?.gainDb)
        assertTrue(db.getLoudness("missing1234") == null)
    }
}
