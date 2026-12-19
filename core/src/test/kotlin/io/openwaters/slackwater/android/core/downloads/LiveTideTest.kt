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
        val levels = liveTideRun(latestTideStretch(readings), now, listOf(ago(20))) { if (it == now) 3.0 else 1.0 }
        assertEquals(listOf(ago(35), ago(20), ago(5), now), levels.map { it.time })
        // Offsets 0 and 4, with the other reading weighted one third.
        assertArrayEquals(doubleArrayOf(2.0, 3.0, 4.0, 6.0), levels.map { it.heightMetres }.toDoubleArray(), 1e-9)
    }

    @Test fun denseFeedKeepsBothEndsAndChecksGapsBeforeThinning() {
        val readings = (0..100_000).map { TidePoint(now.minusMillis(it * 72L), 1.0) }.reversed()
        val stretch = latestTideStretch(readings)
        assertEquals(121, stretch.size)
        assertEquals(readings.first(), stretch.first())
        assertEquals(readings.last(), stretch.last())
        val close = listOf(TidePoint(ago(31), 1.0), TidePoint(ago(31).plusSeconds(59), 1.0), TidePoint(now.minusSeconds(1), 1.0))
        assertEquals(listOf(close.first(), close.last()), latestTideStretch(close))
        val cached = latestTideStretch(close, preserveMinuteEnds = true)
        assertEquals(close, cached)
        assertEquals(latestTideStretch(close), latestTideStretch(cached))
        assertEquals(241, latestTideStretch(readings, preserveMinuteEnds = true).size)
    }

    @Test fun loneReadingExpiresAtFortyFiveMinutes() {
        val readings = listOf(TidePoint(ago(45), 3.0))
        assertEquals(3.0, liveTideRun(readings, now.minusSeconds(1), emptyList()) { 1.0 }.last().heightMetres, 0.0)
        assertTrue(liveTideRun(readings, now, emptyList()) { 1.0 }.isEmpty())
    }
}
