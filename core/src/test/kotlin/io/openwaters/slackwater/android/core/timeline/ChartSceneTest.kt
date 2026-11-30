package io.openwaters.slackwater.android.core.timeline

import io.openwaters.slackwater.*
import io.openwaters.slackwater.android.core.prediction.ChartModel
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.SpeedUnitKind
import java.time.*
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import org.junit.Assert.*
import org.junit.Test

class ChartSceneTest {
    private val origin = Instant.parse("2024-04-08T00:00:00Z")
    private fun t(minute: Long) = origin.plusSeconds(minute * 60)

    // Scrubber §12.6 at slackwater-ios 8ae73ec: clear until six hours before the end, then linear to 85% at it.
    @Test
    fun fogThickensOverTheLastSixHoursOnlyWhereTheSourceEnds() {
        val series = PredictionSeries.Current((0..60).map { CurrentPoint(t(it * 10L), 1.0) }, emptyList(), 90.0, 270.0)
        val end = t(600)
        val fogged = ChartScene(series, emptyList(), 0.5, false, end)
        assertEquals(0.0, fogged.fog(t(0)), 0.0)
        assertEquals(0.0, fogged.fog(t(240)), 0.0)
        assertEquals(0.425, fogged.fog(t(420)), 1e-9)
        assertEquals(0.85, fogged.fog(end), 0.0)
        assertEquals(0.85, fogged.fog(t(700)), 0.0)
        assertEquals(0.0, ChartScene(series, emptyList(), 0.5, false).fog(end), 0.0)
    }

    @Test
    fun lullsAreNamedAsMinimaAndAreStopsOfTheirOwn() {
        val series = PredictionSeries.Current(
            (0..24).map { CurrentPoint(t(it * 10L), 1.5 + 0.8 * cos(PI * it / 6.0)) },
            listOf(CurrentEvent(t(0), 2.3, CurrentEventKind.MAX_FLOOD), CurrentEvent(t(60), 0.7, CurrentEventKind.MIN_FLOOD),
                CurrentEvent(t(120), 2.3, CurrentEventKind.MAX_FLOOD), CurrentEvent(t(180), -0.7, CurrentEventKind.MIN_EBB)),
            90.0, 270.0
        )
        val scene = ChartScene(series, emptyList(), 0.0, false)
        assertEquals(listOf(t(0) to ChartStop.Flood, t(60) to ChartStop.MinFlood, t(120) to ChartStop.Flood, t(180) to ChartStop.MinEbb),
            scene.water.map { it.at to it.stop })
        assertEquals(ChartMark(t(60), ChartStop.MinFlood, 0.7), scene.commentary(t(30)))
        assertEquals("Minimum flood", scene.lead(t(60), false, SpeedUnitKind.KNOTS, false, Locale.US).state)
        assertEquals("Minimum ebb", scene.lead(t(180), false, SpeedUnitKind.KNOTS, false, Locale.US).state)
        // Between turns the water is named by its direction, as before.
        assertEquals("Flooding", scene.lead(t(90), false, SpeedUnitKind.KNOTS, false, Locale.US).state)
        assertTrue(ChartStop.MinFlood.turning && ChartStop.MinFlood.flood)
        assertTrue(ChartStop.MinEbb.turning && !ChartStop.MinEbb.flood)
        assertFalse(ChartStop.Slack.turning)
    }

    @Test
    fun aTurningMarkCarriesTheEventSpeedNotTheSampledCurve() {
        // A 0.0398 kn minimum between 0.051 kn samples: the curve there reads 0.1 to one place, the event 0.0.
        val series = PredictionSeries.Current(
            listOf(CurrentPoint(t(0), 0.051), CurrentPoint(t(10), 0.051)),
            listOf(CurrentEvent(t(5), 0.0398, CurrentEventKind.MIN_FLOOD)), 90.0, 270.0
        )
        val mark = ChartScene(series, emptyList(), 0.0, false).water.single()
        assertEquals(0.0398, mark.speed!!, 1e-9)
        assertEquals(0.0398, mark.printedSpeed(0.051), 1e-9)
        assertEquals(0.051, ChartMark(t(5), ChartStop.High).printedSpeed(-0.051), 1e-9)
        assertNull(ChartScene(series.copy(events = listOf(CurrentEvent(t(5), 0.0, CurrentEventKind.SLACK))), emptyList(), 0.0, false)
            .water.single().speed)
    }

    @Test
    fun weakOneSidedWaterHasAWindowButNoSlackAndDerivedGatesNeverInventAMagnitude() {
        val weak = PredictionSeries.Current(
            listOf(CurrentPoint(t(0), 0.1), CurrentPoint(t(60), 0.2)),
            emptyList(),
            90.0,
            270.0
        )
        val scene = ChartScene(weak, emptyList(), 0.5, false)
        assertEquals(listOf(t(0) to t(60)), scene.windows.map { it.start to it.end })
        assertTrue(scene.water.isEmpty())
        assertEquals(
            "Flooding",
            scene.lead(t(30), false, SpeedUnitKind.KNOTS, false, Locale.US).state
        )
        val derived = PredictionSeries.Derived(
            listOf(
                PredictionSeries.DerivedSlack(t(0), ExtremeKind.LOW),
                PredictionSeries.DerivedSlack(t(120), ExtremeKind.HIGH)
            )
        )
        val schematic = ChartScene(derived, emptyList(), 0.5, false)
        assertEquals(1.0, schematic.at(t(60))!!, 0.001)
        assertEquals(0.0, schematic.at(t(-10))!!, 0.0)
        assertEquals(
            ChartLead("Flooding"),
            schematic.lead(t(60), false, SpeedUnitKind.KNOTS, false, Locale.US)
        )
        assertEquals(
            ChartLead("Slack"),
            schematic.lead(t(12), true, SpeedUnitKind.KNOTS, true, Locale.US)
        )
    }

    /** Issue #76: the detail lead reads the same neighbouring slacks as the card when its data holds none. */
    @Test
    fun aDerivedLeadWithNoSlackLoadedReadsTheNearestSlacksOutside() {
        val gap = PredictionSeries.Derived(emptyList(), PredictionSeries.DerivedSlack(t(-60), ExtremeKind.LOW),
            PredictionSeries.DerivedSlack(t(300), ExtremeKind.HIGH))
        val scene = ChartScene(gap, emptyList(), 0.5, false)
        assertEquals(ChartLead("Flooding"), scene.lead(t(120), false, SpeedUnitKind.KNOTS, false, Locale.US))
        // The neighbours give the phase only: nothing is drawn or marked past the loaded slacks.
        assertTrue(scene.points.isEmpty())
        assertTrue(scene.water.isEmpty())
    }

    @Test
    fun visualStopAndTapShareTheEarlierOfDaylightAndWaterWithinCoverage() {
        val points = listOf(TidePoint(t(0), 0.0), TidePoint(t(180), 1.0))
        val series = PredictionSeries.Tide(
            points,
            emptyList(),
            listOf(TideExtreme(t(100), 1.0, ExtremeKind.HIGH))
        )
        val day = TimelineDay(LocalDate.of(2024, 4, 8), sunrise = t(100), sunset = t(200))
        val sky = ChartScene(series, listOf(day), 0.5, true)
        assertEquals(ChartMark(t(100), ChartStop.Sunrise), sky.commentary(t(20)))
        assertNull(sky.commentary(t(100).minusSeconds(1)))
        assertEquals(
            ChartStop.High,
            ChartScene(series, listOf(day), 0.5, false).commentary(t(20))?.stop
        )
    }

    @Test
    fun boundedWindowsHaveAnOpeningAndClosingButACroppedEndHasNoClosing() {
        val samples = listOf(-1.0, 0.0, 1.0).mapIndexed { index, value ->
            CurrentPoint(
                t(index * 60L),
                value
            )
        }
        val series = PredictionSeries.Current(
            samples,
            listOf(CurrentEvent(t(60), 0.0, CurrentEventKind.SLACK)),
            0.0,
            180.0
        )
        val scene = ChartScene(series, emptyList(), 0.5, false)
        assertEquals(
            listOf(ChartStop.Open, ChartStop.Slack, ChartStop.Close),
            scene.water.map { it.stop })
        assertEquals(t(30), scene.water.first().at)
        val clipped = ChartScene(series.copy(points = samples.take(2)), emptyList(), 0.5, false)
        assertFalse(clipped.water.any { it.stop == ChartStop.Close })
    }

    @Test
    fun actualModelReadingUsesSelectedSecondAndClassifiesYearOncePerModel() {
        var calls = 0
        val model = ChartModel.Current({ a, _, _ -> listOf(CurrentPoint(a, 2.25)) }, { start, end ->
            calls++
            assertEquals(Instant.parse("2024-01-01T08:00:00Z"), start)
            assertEquals(Instant.parse("2025-01-01T08:00:00Z").minusNanos(1), end)
            listOf(CurrentEvent(t(10), -3.0, CurrentEventKind.MAX_EBB))
        })
        val series = PredictionSeries.Current(
            listOf(CurrentPoint(t(0), 1.0), CurrentPoint(t(60), 1.0)),
            emptyList(),
            90.0,
            270.0
        )
        val scene = ChartScene(series, emptyList(), 0.5, false)
        assertEquals(
            "2.3",
            scene.lead(t(20), false, SpeedUnitKind.KNOTS, false, Locale.US, model).value
        )
        repeat(2) { assertFalse(model.isReach(2024, ZoneId.of("America/Vancouver"))) }
        assertEquals(1, calls)
    }

    @Test
    fun localSolarEclipseChangesTheSkyAtPeakAndScopeExcludesDistantStations() {
        val dallas = SkyScene(32.78, -96.8, origin, t(1440), emptyList())
        val peak = dallas.peaks.single()
        assertTrue(dallas.frame(peak)!!.obscuration > 0.98)
        assertEquals(0.0, dallas.frame(t(0))!!.obscuration, 0.0)
        val night = dallas.frame(t(480))!!
        assertTrue(night.stars.size > 20)
        // The star field can be placed apart from the bodies, and is the same field either way.
        assertEquals(night.stars, dallas.stars(t(480)))
        assertEquals(night.copy(stars = emptyList()), dallas.frame(t(480), stars = false))
        assertTrue(dallas.stars(t(0)).isEmpty())
        assertTrue(SkyScene(-33.9, 151.2, origin, t(1440), emptyList()).peaks.isEmpty())
    }

    @Test
    fun selectingTheFastestTideStopAdvancesCommentaryAndLeadKeepsTheMeasuredRate() {
        val points = listOf(TidePoint(t(0), 0.0), TidePoint(t(60), 1.0), TidePoint(t(120), 1.5))
        val rates =
            listOf(TideRatePoint(t(0), 0.5), TideRatePoint(t(60), 0.8), TideRatePoint(t(120), 0.0))
        val series =
            PredictionSeries.Tide(points, rates, listOf(TideExtreme(t(120), 1.5, ExtremeKind.HIGH)))
        val scene = ChartScene(series, emptyList(), 0.5, false)
        assertEquals(ChartStop.Rise, scene.commentary(t(0))?.stop)
        assertEquals(ChartStop.High, scene.commentary(t(60))?.stop)
        val fast = scene.lead(t(60), false, SpeedUnitKind.KNOTS, false, Locale.US)
        assertEquals(0.8, fast.rate!!, 0.0)
        assertEquals("Rising 0.80 m/hr", fast.state)
        assertEquals("High", scene.lead(t(120), false, SpeedUnitKind.KNOTS, false, Locale.US).state)
    }

    @Test
    fun drawingAHaloLeavesSlackJoinedToBlueInsideAWindow() {
        val points = listOf(-1.0, 0.0, 1.0).mapIndexed { i, v -> CurrentPoint(t(i * 60L), v) }
        val series = PredictionSeries.Current(
            points,
            listOf(CurrentEvent(t(60), 0.0, CurrentEventKind.SLACK)),
            0.0,
            180.0
        )
        assertEquals(
            listOf(t(30) to t(90)),
            ChartScene(series, emptyList(), 0.5, false).slackInkEdges
        )
        assertEquals(
            listOf(t(50) to t(70)),
            ChartScene(series, emptyList(), 0.0, false).slackInkEdges
        )
    }

    @Test
    fun aLocallyPartialEclipseRetainsAnOffsetBite() {
        val vancouver = SkyScene(49.28, -123.12, origin, t(1440), emptyList())
        val peak = vancouver.peaks.single()
        val maximum = vancouver.frame(peak)!!.obscuration
        assertTrue(maximum > 0.0 && maximum < 0.5)
        assertTrue(vancouver.frame(peak.minusSeconds(1200))!!.obscuration < maximum)
    }


    /** Scrubber §9.2: the lead keeps the full speed of water whose set is unknown, with no phase word or set. */
    @Test fun theLeadOfASpeedWithoutADirectionHasNoPhase() {
        val start = Instant.parse("2026-06-01T00:00:00Z")
        val series = PredictionSeries.Current(listOf(
            CurrentPoint(start, 1.0, 1.0, 135.0),
            CurrentPoint(start.plusSeconds(900), 1.0, 1.2, null, magnitudeIsKnown = true),
            CurrentPoint(start.plusSeconds(1800), 1.0, 1.0, 135.0),
        ), emptyList(), 135.0, 315.0)
        val scene = ChartScene(series, emptyList(), 0.5, false)
        val lead = scene.lead(start.plusSeconds(900), false, SpeedUnitKind.KNOTS, false, Locale.US)
        assertEquals(ChartLead("", "1.2", "kn", rotaryUnknown = true), lead)
        assertFalse(scene.lead(start, false, SpeedUnitKind.KNOTS, false, Locale.US).rotaryUnknown)
    }

    @Test
    fun aMeasuredCurrentDrawsThePairAtItsThresholdAndOtherTracksKeepTheirReferenceMarks() {
        val current = PredictionSeries.Current(listOf(CurrentPoint(t(0), 1.0), CurrentPoint(t(60), -1.0)), emptyList(), 90.0, 270.0)
        assertEquals(0.5, ChartScene(current, emptyList(), 0.5, false).thresholdLines!!, 0.0)
        assertEquals(2.0, ChartScene(current, emptyList(), 2.0, false).thresholdLines!!, 0.0)
        assertNull(ChartScene(current, emptyList(), 0.0, false).thresholdLines)
        val tide = PredictionSeries.Tide(listOf(TidePoint(t(0), 1.0)), listOf(TideRatePoint(t(0), 0.0)), emptyList())
        assertNull(ChartScene(tide, emptyList(), 0.5, false).thresholdLines)
        val derived = PredictionSeries.Derived(listOf(PredictionSeries.DerivedSlack(t(0), ExtremeKind.LOW)))
        assertNull(ChartScene(derived, emptyList(), 0.5, false).thresholdLines)
    }
}
