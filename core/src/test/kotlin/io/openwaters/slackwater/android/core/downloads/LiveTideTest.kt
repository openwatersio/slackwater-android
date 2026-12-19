package io.openwaters.slackwater.android.core.downloads

import io.openwaters.slackwater.TidePoint
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class LiveTideTest {
    private val now = Instant.parse("2026-07-15T12:00:00Z")
    private fun ago(minutes: Long) = now.minusSeconds(minutes * 60)

    @Test fun smoothsOnlyTheLastStretchAndCarriesTheGapForward() {
        val readings = listOf(TidePoint(ago(66), 100.0), TidePoint(ago(35), 1.0), TidePoint(ago(5), 5.0))
        val levels = liveTideRun(readings, now, listOf(ago(20))) { if (it == now) 3.0 else 1.0 }
        assertEquals(listOf(ago(35), ago(20), ago(5), now), levels.map { it.time })
        // Offsets 0 and 4, with the other reading weighted one third.
        assertArrayEquals(doubleArrayOf(2.0, 3.0, 4.0, 6.0), levels.map { it.heightMetres }.toDoubleArray(), 1e-9)
    }

    @Test fun loneReadingExpiresAtFortyFiveMinutes() {
        val readings = listOf(TidePoint(ago(45), 3.0))
        assertEquals(3.0, liveTideRun(readings, now.minusSeconds(1), emptyList()) { 1.0 }.last().heightMetres, 0.0)
        assertTrue(liveTideRun(readings, now, emptyList()) { 1.0 }.isEmpty())
    }
}
