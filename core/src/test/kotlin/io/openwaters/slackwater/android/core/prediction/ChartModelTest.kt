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

    private fun reference() = Station(listOf(HarmonicConstituent("M2", 1.2, 40.0), HarmonicConstituent("K1", 0.4, 120.0)), 2.0)

    /**
     * #247: a subordinate model framed by its prepared curve reads the engine's height from it, between seconds as the
     * engine is asked, and nothing where it wasn't prepared, without asking the engine.
     */
    @Test fun aFramedSubordinateModelReadsItsCurveAndNothingPastIt() {
        val station = SubordinateTideStation(reference(), 1800.0, -2400.0, HeightOffset.Ratio(1.1, 0.9))
        val from = second
        val to = second.plusSeconds(86400)
        var asked = 0
        val model = ChartModel.Tide(subordinate = true, curve = station::curve) { a, b, step -> asked++; station.heights(a, b, step) }
        val framed = model.framed(requireNotNull(model.prepared(from, to)))
        for (moment in listOf(from, from.plusMillis(43_200_500), to)) {
            assertEquals(model.height(moment)!!, framed.height(moment)!!, 0.0)
        }
        val engineCalls = asked
        assertNull(framed.height(to.plusSeconds(4 * 86400)))
        assertNull(framed.height(from.minusSeconds(4 * 86400)))
        assertEquals("The framed model asked the engine", engineCalls, asked)
    }

    /** A model without a curve to prepare, a harmonic one or one the engine rejects, has no prepared curve. */
    @Test fun aModelWithoutACurveHasNothingPrepared() {
        assertNull(ChartModel.Tide(subordinate = false, heights = reference()::heights).prepared(second, second))
        val rejected = ChartModel.Tide(subordinate = true, curve = { _, _ -> throw IllegalArgumentException("Unrepresentable") },
            heights = reference()::heights)
        assertNull(rejected.prepared(second, second))
        // A window that ends before it starts is rejected too, rather than failing the chart.
        val station = SubordinateTideStation(reference(), 1800.0, -2400.0, HeightOffset.Ratio(1.1, 0.9))
        assertNull(ChartModel.Tide(subordinate = true, curve = station::curve, heights = station::heights)
            .prepared(second, second.minusSeconds(1)))
    }

    /**
     * A window that starts between seconds is prepared from its whole second, so a moment in that second reads its
     * height rather than leaving the frame to the engine.
     */
    @Test fun aFractionalWindowStartReadsItsFirstSecond() {
        val station = SubordinateTideStation(reference(), 1800.0, -2400.0, HeightOffset.Ratio(1.1, 0.9))
        val prepared = PreparedTide.prepare(station::curve, second.plusMillis(400), second.plusSeconds(86400))
        assertEquals(station.heights(second, second.plusSeconds(1), 1.0).first().heightMetres,
            prepared.height(second.plusMillis(700))!!, 0.0)
        assertNull("Before the window", prepared.height(second.minusSeconds(1)))
    }

    /**
     * A curve prepared for a later window joins the one prepared earlier, preparing only what it doesn't cover, and
     * reads the same as a curve prepared for the whole span at once, across the edge between the two.
     */
    @Test fun aCurvePreparedForAWiderWindowJoinsTheEarlierOne() {
        val station = SubordinateTideStation(reference(), 1800.0, -2400.0, HeightOffset.Fixed(0.2, -0.1))
        val windows = mutableListOf<Pair<Instant, Instant>>()
        val prepare = { a: Instant, b: Instant -> windows += a to b; station.curve(a, b) }
        val end = second.plusSeconds(7 * 86400)
        val early = PreparedTide.prepare(prepare, second, second.plusSeconds(3 * 86400))
        windows.clear()
        val joined = PreparedTide.prepare(prepare, second.plusSeconds(2 * 86400), end, early)
        assertEquals("Only the part the earlier curve didn't cover was prepared",
            listOf(second.plusSeconds(3 * 86400) to end), windows)
        // And a curve prepared for a window before the known one, as the chart prepares the days before the selection's.
        val late = PreparedTide.prepare(prepare, second.plusSeconds(4 * 86400), end)
        windows.clear()
        val prepended = PreparedTide.prepare(prepare, second, second.plusSeconds(5 * 86400), late)
        assertEquals(listOf(second to second.plusSeconds(4 * 86400)), windows)
        val whole = PreparedTide.prepare(prepare, second, end)
        assertTrue(joined.covers(second) && joined.covers(end))
        assertTrue(prepended.covers(second) && prepended.covers(end))
        for (minutes in 0L..7 * 24 * 60 step 7) {
            val at = second.plusSeconds(minutes * 60)
            assertEquals("At $at", whole.height(at)!!, joined.height(at)!!, 0.0)
            assertEquals("At $at", whole.height(at)!!, prepended.height(at)!!, 0.0)
        }
        // Trimmed to a later window, the pieces it no longer shows go, the rest read as before, and nothing is prepared.
        windows.clear()
        val trimmed = requireNotNull(joined.trimmedTo(second.plusSeconds(4 * 86400), end))
        assertFalse(trimmed.covers(second))
        assertTrue(trimmed.covers(second.plusSeconds(3 * 86400)) && trimmed.covers(end))
        assertEquals(whole.height(end.minusSeconds(3600))!!, trimmed.height(end.minusSeconds(3600))!!, 0.0)
        assertEquals(emptyList<Pair<Instant, Instant>>(), windows)
        assertTrue("A trim that keeps every piece keeps the same curve", joined.trimmedTo(second, end) === joined)
        assertNull(joined.trimmedTo(end.plusSeconds(86400), end.plusSeconds(2 * 86400)))
        // A window apart from the known curve starts afresh.
        val apart = PreparedTide.prepare(prepare, end.plusSeconds(30 * 86400), end.plusSeconds(31 * 86400), early)
        assertFalse(apart.covers(second))
        assertNull(apart.height(second))
    }
}
