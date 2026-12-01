package io.openwaters.slackwater.android.data

import io.openwaters.slackwater.SubordinateTideStation
import io.openwaters.slackwater.android.core.prediction.PreparedTide
import io.openwaters.slackwater.database.StationDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.random.Random

/**
 * #247: a subordinate station's height read from the engine's curve, prepared once for a window, is the engine's own
 * point reading at every moment, to the last bit. Checked at every bundled subordinate tide station, including those
 * that reference Honolulu, the slowest group for the engine. `SubordinateCurveParityTest` runs it on the JVM and
 * `SubordinateCurveParityDeviceTest` on a device, where the app reads it.
 */
abstract class SubordinateCurveParity {
    protected abstract val database: StationDatabase

    /** Random moments checked at each station. */
    protected open val randomMoments = 40

    /** Turns checked at each station, each with the seconds either side of it. */
    protected open val turnsChecked = Int.MAX_VALUE

    private fun engine(station: SubordinateTideStation, second: Instant): Double? = try {
        station.heights(second, second.plusSeconds(1), 1.0).firstOrNull { it.time == second }?.heightMetres
    } catch (_: IllegalArgumentException) {
        null
    }

    private class Census { var moments = 0; var unanswered = 0; var raw = 0 }

    private fun check(id: String, from: Instant, to: Instant, census: Census) {
        val row = requireNotNull(database.station(id))
        val reference = requireNotNull(database.station(requireNotNull(row.tideOffsets).reference))
        val station = tideSubordinate(row, tideReference(reference))
        // Prepared in pieces joined either side of a curve prepared earlier, as the chart prepares the rest of its
        // window around the day it prepared first: the middle day, then everything before and after it.
        val middle = from.plusSeconds((to.epochSecond - from.epochSecond) / 2)
        val prepared = PreparedTide.prepare(station::curve, from, to,
            PreparedTide.prepare(station::curve, middle.minusSeconds(43200), middle.plusSeconds(43200)))
        val random = Random(id.hashCode())
        val turns = station.extremes(from, to).map { it.time }
        // The window's ends, the joins, random moments, and each turn with the seconds either side of it, where the
        // engine changes the knots it draws between.
        val moments = listOf(from, to, middle.minusSeconds(43200), middle.plusSeconds(43200)) +
            List(randomMoments) { from.plusSeconds(random.nextLong(to.epochSecond - from.epochSecond + 1)) } +
            turns.shuffled(random).take(turnsChecked).flatMap { listOf(it.minusSeconds(1), it, it.plusSeconds(1)) }.filter { it in from..to }
        val near = station.extremes(from.minusSeconds(3 * 86400), to.plusSeconds(3 * 86400))
        for (moment in moments) {
            val second = moment.truncatedTo(ChronoUnit.SECONDS)
            val actual = prepared.height(moment)
            census.moments++
            if (actual == null) { census.unanswered++; continue }
            val expected = requireNotNull(engine(station, second))
            assertEquals("$id at $moment", expected, actual, 0.0)
            // Halfway through the second, as a drag leaves the selection, the lead still reads that whole second.
            val between = second.plusMillis(500)
            if (between <= to) assertEquals("$id at $between", expected, requireNotNull(prepared.height(between)), 0.0)
            // Seconds whose filtered turns don't surround the engine's first 15-hour search: it draws between raw
            // turns there, or failing those searches farther. They are counted together, since the engine keeps its
            // raw turns to itself; its own tests cover the farther search.
            val before = near.lastOrNull { it.time <= second }?.time
            val after = near.firstOrNull { it.time >= second.plusSeconds(1) }?.time
            if (before == null || after == null || second.epochSecond - before.epochSecond > 15 * 3600 ||
                after.epochSecond - second.epochSecond - 1 > 15 * 3600) census.raw++
        }
        // Past the prepared window, the curve leaves the moment to the engine.
        assertNull(prepared.height(to.plusSeconds(3 * 86400)))
    }

    /**
     * Read over the two seconds around it, this fractional moment at Waimea Bay reaches a low the whole second's
     * reading doesn't, and the engine draws between other knots: 0.51 m rather than 0.49 m. The lead reads the whole
     * second, as the engine's point reading does.
     */
    @Test fun aFractionalMomentReadsItsWholeSecond() {
        val row = requireNotNull(database.station("noaa/1611401"))
        val station = tideSubordinate(row, tideReference(requireNotNull(database.station(requireNotNull(row.tideOffsets).reference))))
        val second = Instant.parse("2026-11-13T17:57:35Z")
        val prepared = PreparedTide.prepare(station::curve, second.minusSeconds(43200), second.plusSeconds(43200))
        assertEquals(requireNotNull(engine(station, second)), requireNotNull(prepared.height(second.plusMillis(500))), 0.0)
    }

    @Test fun everyStationReferencingHonoluluReadsTheEngineHeightFromItsCurve() {
        val ids = database.filter { it.tideOffsets?.reference == "noaa/1612340" }.map { it.id }
        assertTrue("Fewer Honolulu subordinates than the slow group in #247", ids.size >= 11)
        val census = Census()
        ids.forEach { check(it, Instant.parse("2027-06-14T10:00:00Z"), Instant.parse("2027-06-21T10:00:00Z"), census) }
        assertEquals("Moments the curve gave no height", 0, census.unanswered)
    }

    @Test fun everyBundledSubordinateStationReadsTheEngineHeightFromItsCurve() {
        val census = Census()
        database.filter { it.tideOffsets != null }.forEach {
            check(it.id, Instant.parse("2026-11-03T07:00:00Z"), Instant.parse("2026-11-10T07:00:00Z"), census)
        }
        assertEquals("Moments the curve gave no height", 0, census.unanswered)
        assertTrue("No moment drew between raw turns or searched farther, so that path went unchecked", census.raw > 0)
    }
}
