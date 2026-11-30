package io.openwaters.slackwater.android.core.prediction

import io.openwaters.slackwater.HarmonicConstituent
import io.openwaters.slackwater.HeightOffset
import io.openwaters.slackwater.Station
import io.openwaters.slackwater.SubordinateTideStation
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartModelTest {
    private val second = Instant.parse("2026-11-06T03:00:00Z")

    /**
     * A drag can stop between two seconds; the lead reads the engine at the second it is in, over the one-second window
     * iOS's lead asks for (`TideDetailView.exactHeight`), which sets the nodal corrections (scrubber §9.1).
     */
    @Test fun aMomentBetweenSecondsReadsTheEngineAtItsWholeSecondAsIosAsks() {
        val station = Station(listOf(HarmonicConstituent("M2", 1.0, 0.0)), 2.474907875531561)
        val model = ChartModel.Tide(subordinate = false, heights = station::heights)
        val whole = station.heights(second, second.plusSeconds(1), 1.0).first().heightMetres
        val next = station.heights(second.plusSeconds(1), second.plusSeconds(2), 1.0).first().heightMetres
        // The two seconds differ, so a reading between them would land between them too.
        assertNotEquals(whole, next, 1e-9)
        assertEquals(whole, model.height(second.plusMillis(500))!!, 0.0)
        assertEquals(whole, model.height(second.plusNanos(999_999_999))!!, 0.0)
        assertEquals(whole, model.height(second)!!, 0.0)
    }

    /** An engine that can't give a height there leaves the lead on the loaded samples rather than failing the frame. */
    @Test fun anEngineThatRejectsTheMomentGivesNoHeight() {
        val model = ChartModel.Tide(subordinate = true) { _, _, _ ->
            throw IllegalArgumentException("Cannot bracket subordinate curve")
        }
        assertNull(model.height(second))
    }

    private fun reference(scale: Double = 1.0) = Station(listOf(HarmonicConstituent("M2", 1.2 * scale, 40.0),
        HarmonicConstituent("K1", 0.4 * scale, 120.0)), 2.0 * scale)

    /**
     * #247: a subordinate model framed by its turns reads the engine's height from them, between seconds as the engine
     * is asked, and nothing where they weren't found, without asking the engine.
     */
    @Test fun aFramedSubordinateModelReadsItsTurnsAndNothingPastThem() {
        val station = SubordinateTideStation(reference(), 1800.0, -2400.0, HeightOffset.Ratio(1.1, 0.9))
        val from = second
        val to = second.plusSeconds(86400)
        var asked = 0
        val model = ChartModel.Tide(subordinate = true, turns = { a, b, known ->
            SubordinateTideKnots.find(station, reference(SubordinateTideKnots.REFERENCE_SCALE), true, a, b, known)
        }) { a, b, step -> asked++; station.heights(a, b, step) }
        val framed = model.framed(requireNotNull(model.knots(from, to)))
        for (moment in listOf(from, from.plusMillis(43_200_500), to)) {
            assertEquals(model.height(moment)!!, framed.height(moment)!!, 0.0)
        }
        val engineCalls = asked
        assertNull(framed.height(to.plusSeconds(4 * 86400)))
        assertNull(framed.height(from.minusSeconds(4 * 86400)))
        assertEquals("The framed model asked the engine", engineCalls, asked)
    }

    /** A model without turns to find, a harmonic one or one the engine rejects, has no knots. */
    @Test fun aModelWithoutTurnsHasNoKnots() {
        assertNull(ChartModel.Tide(subordinate = false, heights = reference()::heights).knots(second, second))
        val rejected = ChartModel.Tide(subordinate = true, turns = { _, _, _ -> throw IllegalArgumentException("Unrepresentable") },
            heights = reference()::heights)
        assertNull(rejected.knots(second, second))
    }

    /**
     * The engine's subordinate search goes twice as far only when the reference has a constituent slower than the first
     * search's 15 hours, by its own definition's speed where it has one.
     */
    @Test fun theSecondSearchNeedsAConstituentSlowerThanTheFirstSearch() {
        assertTrue(SubordinateTideKnots.searchesTwice(listOf("M2" to 1.0, "K1" to 0.2), emptyMap()))
        assertFalse(SubordinateTideKnots.searchesTwice(listOf("M2" to 1.0, "K1" to 0.0), emptyMap()))
        assertTrue(SubordinateTideKnots.searchesTwice(listOf("M2" to 1.0, "Q1" to 0.2), emptyMap()))
        assertFalse(SubordinateTideKnots.searchesTwice(listOf("M2" to 1.0, "M4" to 0.2), emptyMap()))
        assertTrue(SubordinateTideKnots.searchesTwice(listOf("M2" to 1.0, "X1" to 0.2), mapOf("X1" to 13.3986609)))
        assertFalse(SubordinateTideKnots.searchesTwice(listOf("K1" to 0.2), mapOf("K1" to 28.9841042)))
    }

    /**
     * Turns found for a later window join those found earlier, searching only what they don't reach, and read the same
     * as turns found for the whole span at once, across the edge between the two searches.
     */
    @Test fun turnsFoundForAWiderWindowJoinTheEarlierOnes() {
        val station = SubordinateTideStation(reference(), 1800.0, -2400.0, HeightOffset.Fixed(0.2, -0.1))
        val scaled = reference(SubordinateTideKnots.REFERENCE_SCALE)
        val end = second.plusSeconds(7 * 86400)
        val early = SubordinateTideKnots.find(station, scaled, true, second, second.plusSeconds(3 * 86400))
        val joined = SubordinateTideKnots.find(station, scaled, true, second.plusSeconds(2 * 86400), end, early)
        // And turns found for a window before the known ones, as the chart finds the days before the selection's.
        val late = SubordinateTideKnots.find(station, scaled, true, second.plusSeconds(4 * 86400), end)
        val prepended = SubordinateTideKnots.find(station, scaled, true, second, second.plusSeconds(5 * 86400), late)
        val whole = SubordinateTideKnots.find(station, scaled, true, second, end)
        assertTrue(joined.reaches(second) && joined.reaches(end))
        assertTrue(prepended.reaches(second) && prepended.reaches(end))
        for (minutes in 0L..7 * 24 * 60 step 7) {
            val at = second.plusSeconds(minutes * 60)
            assertEquals("At $at", whole.height(at)!!, joined.height(at)!!, 0.0)
            assertEquals("At $at", whole.height(at)!!, prepended.height(at)!!, 0.0)
        }
        // A window apart from the known turns starts afresh.
        val apart = SubordinateTideKnots.find(station, scaled, true, end.plusSeconds(30 * 86400), end.plusSeconds(31 * 86400), early)
        assertFalse(apart.reaches(second))
    }
}
