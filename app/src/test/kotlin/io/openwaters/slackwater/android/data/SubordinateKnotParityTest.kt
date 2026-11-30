package io.openwaters.slackwater.android.data

import io.openwaters.slackwater.SubordinateTideStation
import io.openwaters.slackwater.android.core.prediction.SubordinateTideKnots
import io.openwaters.slackwater.database.StationDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.random.Random

/**
 * #247: a subordinate station's height read from its turns, found once for a window, is the engine's own height at
 * every moment, to the last bit. Checked at every bundled subordinate tide station, including those that reference
 * Honolulu, the slowest group for the engine.
 */
class SubordinateKnotParityTest {
    private val database = StationDatabase.open(File("src/main/assets/slackwater/stations.tcdb"))

    private fun engine(station: SubordinateTideStation, second: Instant): Double? = try {
        station.heights(second, second.plusSeconds(1), 1.0).firstOrNull { it.time == second }?.heightMetres
    } catch (_: IllegalArgumentException) {
        null
    }

    private class Census { var moments = 0; var unanswered = 0; var raw = 0; var second = 0 }

    private fun check(id: String, from: Instant, to: Instant, census: Census) {
        val row = requireNotNull(database.station(id))
        val reference = requireNotNull(database.station(requireNotNull(row.tideOffsets).reference))
        val station = tideSubordinate(row, tideReference(reference))
        // Found in searches joined either side of turns already found, as the chart finds the rest of its window around
        // the day it searched first: the middle day, then everything before and after it.
        val middle = from.plusSeconds((to.epochSecond - from.epochSecond) / 2)
        val knots = subordinateKnots(station, reference, from, to,
            subordinateKnots(station, reference, middle.minusSeconds(43200), middle.plusSeconds(43200)))
        // The same turns, with the engine's second search left out, tell which moments needed it.
        val scaled = tideReference(reference, SubordinateTideKnots.REFERENCE_SCALE)
        val firstSearch = SubordinateTideKnots.find(station, scaled, false, from, to)
        val random = Random(id.hashCode())
        val turns = station.extremes(from, to).map { it.time }
        // The window's ends, random moments, and each turn with the seconds either side of it, where the engine
        // changes the knots it draws between.
        val moments = listOf(from, to) + List(40) { from.plusSeconds(random.nextLong(to.epochSecond - from.epochSecond + 1)) } +
            turns.flatMap { listOf(it.minusSeconds(1), it, it.plusSeconds(1)) }.filter { it in from..to }
        val near = station.extremes(from.minusSeconds(3 * 86400), to.plusSeconds(3 * 86400))
        for (moment in moments) {
            val second = moment.truncatedTo(ChronoUnit.SECONDS)
            val actual = knots.height(moment)
            census.moments++
            if (actual == null) { census.unanswered++; continue }
            assertEquals("$id at $moment", requireNotNull(engine(station, second)), actual, 0.0)
            // Seconds whose filtered turns don't surround the engine's first search: it draws between raw turns there,
            // or failing those searches twice as far.
            val before = near.lastOrNull { it.time <= second }?.time
            val after = near.firstOrNull { it.time >= second.plusSeconds(1) }?.time
            val filteredMiss = before == null || after == null || second.epochSecond - before.epochSecond > 15 * 3600 ||
                after.epochSecond - second.epochSecond - 1 > 15 * 3600
            if (firstSearch.height(moment) == null) census.second++ else if (filteredMiss) census.raw++
        }
        // Past the loaded window, the turns leave the moment to the engine.
        assertNull(knots.height(to.plusSeconds(3 * 86400)))
    }

    @Test fun everyStationReferencingHonoluluReadsTheEngineHeightFromItsTurns() {
        val ids = database.filter { it.tideOffsets?.reference == "noaa/1612340" }.map { it.id }
        assertTrue("Fewer Honolulu subordinates than the slow group in #247", ids.size >= 11)
        val census = Census()
        ids.forEach { check(it, Instant.parse("2027-06-14T10:00:00Z"), Instant.parse("2027-06-21T10:00:00Z"), census) }
        assertEquals("Moments the turns gave no height", 0, census.unanswered)
    }

    @Test fun everyBundledSubordinateStationReadsTheEngineHeightFromItsTurns() {
        val census = Census()
        database.filter { it.tideOffsets != null }.forEach {
            check(it.id, Instant.parse("2026-11-03T07:00:00Z"), Instant.parse("2026-11-10T07:00:00Z"), census)
        }
        assertEquals("Moments the turns gave no height", 0, census.unanswered)
        assertTrue("No moment drew between raw turns, so that path went unchecked", census.raw > 0)
        assertTrue("No moment needed the second search, so that path went unchecked", census.second > 0)
    }
}
